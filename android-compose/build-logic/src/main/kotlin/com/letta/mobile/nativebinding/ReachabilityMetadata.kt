package com.letta.mobile.nativebinding

import groovy.json.JsonOutput

/**
 * The desktop native image's reachability metadata for [NativeBindingSurface], computed from the
 * classes actually on the runtime classpath, so a new UniFFI struct or callback inside a declared
 * package is registered by the next build with no edit.
 *
 * Entries carry no `typeReached` condition. JNA creates a callback's by-value Structure arguments
 * reflectively, from the callback method's signature, so static analysis never reaches those types
 * and a condition on them would never hold. That is how UniFFI callback Structures crashed the first
 * native build.
 */
object ReachabilityMetadata {
    /** A first-party class uses a JNA type that no binding covers. */
    data class Uncovered(val user: String, val type: String)

    class Result(val reflection: List<Map<String, Any>>, val uncovered: List<Uncovered>) {
        fun toJson(): String = JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("reflection" to reflection))) + "\n"
    }

    fun compute(index: ClassIndex, surface: BindingSurface = NativeBindingSurface): Result {
        val bindings = surface.bindingsFor(NativeTarget.DESKTOP)
        fun bindingOf(name: String) = bindings.firstOrNull { it.covers(name) }

        val entries = sortedMapOf<String, Map<String, Any>>()
        val proxies = sortedSetOf<String>()
        for (cls in index.byName.values) {
            val binding = bindingOf(cls.name)
            if (binding == null && !surface.isFirstParty(cls.name)) continue
            if (binding?.kind == BindingKind.JNI) {
                entries[cls.name] = jniEntry(cls.name)
                continue
            }
            if (cls.name in surface.jnaSupertypes) continue
            val supertypes = index.jnaSupertypesOf(cls.name, surface)
            jnaEntry(cls, supertypes)?.let { entries[cls.name] = it }
            if (cls.isInterface && (NativeBindingSurface.JNA_LIBRARY in supertypes || NativeBindingSurface.JNA_CALLBACK in supertypes)) {
                proxies += cls.name
            }
        }

        val uncovered = index.byName.values
            .filter { surface.isFirstParty(it.name) }
            .flatMap { user ->
                user.references
                    .filter { type ->
                        !surface.isFirstParty(type) && bindingOf(type) == null && index.jnaSupertypesOf(type, surface).isNotEmpty()
                    }
                    .map { Uncovered(user.name, it) }
            }
            .sortedWith(compareBy({ it.type }, { it.user }))

        val reflection = entries.values.toList() + proxies.map { mapOf("type" to mapOf("proxy" to listOf(it))) }
        return Result(reflection, uncovered)
    }

    private fun jniEntry(name: String): Map<String, Any> = linkedMapOf(
        "type" to name,
        "jniAccessible" to true,
        "unsafeAllocated" to true,
        "allDeclaredFields" to true,
        "allDeclaredMethods" to true,
        "allDeclaredConstructors" to true,
    )

    /** The registration for a JNA-reached class, or null when native code never reaches it. */
    private fun jnaEntry(cls: ScannedClass, supertypes: Set<String>): Map<String, Any>? {
        val structure = NativeBindingSurface.JNA_STRUCTURE in supertypes
        val callback = NativeBindingSurface.JNA_CALLBACK in supertypes
        val library = NativeBindingSurface.JNA_LIBRARY in supertypes
        if (!structure && !callback && !library && !cls.hasNativeMethods) return null
        val entry = linkedMapOf<String, Any>("type" to cls.name)
        // JNA's native dispatch calls back into Structures, Callbacks and native methods over JNI.
        if (structure || callback || cls.hasNativeMethods) entry["jniAccessible"] = true
        if (structure) {
            // Field order and values are read through Class.getFields(); instances come from the
            // no-argument constructor, for by-value and by-reference forms alike.
            entry["allDeclaredFields"] = true
            entry["allPublicFields"] = true
            entry["allDeclaredConstructors"] = true
            entry["allPublicConstructors"] = true
        }
        // A Callback's method is found by reflection, a Library's methods map to native symbols, and
        // a directly mapped class registers its native methods by name.
        entry["allDeclaredMethods"] = true
        entry["allPublicMethods"] = true
        return entry
    }
}
