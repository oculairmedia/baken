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

    class Result(val reflection: List<ReflectionEntry>, val uncovered: List<Uncovered>) {
        fun toJson(): String =
            reflection.joinToString(separator = ",\n", prefix = "{\n  \"reflection\": [\n", postfix = "\n  ]\n}\n") {
                "    " + it.toJson()
            }
    }

    fun compute(index: ClassIndex, surface: BindingSurface = NativeBindingSurface): Result {
        val bindings = surface.bindingsFor(NativeTarget.DESKTOP)
        fun bindingOf(name: String) = bindings.firstOrNull { it.covers(name) }

        val entries = sortedMapOf<String, ReflectionEntry>()
        val proxies = sortedSetOf<String>()
        for (cls in index.byName.values) {
            val binding = bindingOf(cls.name)
            if (binding == null && !surface.isFirstParty(cls.name)) continue
            if (binding?.kind == BindingKind.JNI) {
                entries[cls.name] = jniEntry(cls.name)
                continue
            }
            if (cls.name in surface.jnaSupertypes) continue
            val roles = JnaRoles(index.jnaSupertypesOf(cls.name, surface), cls.hasNativeMethods)
            roles.entry(cls.name)?.let { entries[cls.name] = it }
            if (cls.isInterface && roles.proxied) proxies += cls.name
        }

        val uncovered = index.byName.values
            .filter { surface.isFirstParty(it.name) }
            .flatMap { user ->
                user.references
                    .filter { type -> isUncovered(type, surface, index, ::bindingOf) }
                    .map { Uncovered(user.name, it) }
            }
            .sortedWith(compareBy({ it.type }, { it.user }))

        val reflection = entries.values.toList() + proxies.map { ReflectionEntry(type = it, proxy = true) }
        return Result(reflection, uncovered)
    }

    private fun isUncovered(type: String, surface: BindingSurface, index: ClassIndex, bindingOf: (String) -> NativeBinding?): Boolean {
        if (surface.isFirstParty(type) || bindingOf(type) != null) return false
        return index.jnaSupertypesOf(type, surface).isNotEmpty()
    }

    private fun jniEntry(name: String) = ReflectionEntry(
        type = name,
        jniAccessible = true,
        unsafeAllocated = true,
        allDeclaredFields = true,
        allDeclaredMethods = true,
        allDeclaredConstructors = true,
    )

    /** What JNA does with a class, from the JNA supertypes it has and whether it declares native methods. */
    private class JnaRoles(supertypes: Set<String>, private val nativeMethods: Boolean) {
        private val structure = NativeBindingSurface.JNA_STRUCTURE in supertypes
        private val callback = NativeBindingSurface.JNA_CALLBACK in supertypes
        private val library = NativeBindingSurface.JNA_LIBRARY in supertypes
        private val nativeMapped = NativeBindingSurface.JNA_NATIVE_MAPPED in supertypes

        /** A Library or Callback interface: JNA implements it with a dynamic proxy. */
        val proxied: Boolean get() = library || callback

        private val filledOrCalledBack: Boolean get() = structure || callback

        /** JNA's native dispatch calls back into Structures, Callbacks and native methods over JNI. */
        private val calledOverJni: Boolean get() = filledOrCalledBack || nativeMethods

        /** A Library is implemented by a proxy and a NativeMapped value is created by reflection. */
        private val reflected: Boolean get() = library || nativeMapped

        /** The registration for the class, or null when native code never reaches it. */
        fun entry(name: String): ReflectionEntry? {
            if (!calledOverJni && !reflected) return null
            // Structure field order and values are read through Class.getFields(); instances come from
            // the no-argument constructor, for by-value and by-reference forms alike. A Callback's
            // method is found by reflection, a Library's methods map to native symbols, and a directly
            // mapped class registers its native methods by name. NativeMapped values (an HWND a
            // User32 call returns) are created through their no-argument constructor.
            return ReflectionEntry(
                type = name,
                jniAccessible = calledOverJni,
                allDeclaredFields = structure,
                allPublicFields = structure,
                allDeclaredConstructors = structure || nativeMapped,
                allPublicConstructors = structure || nativeMapped,
                allDeclaredMethods = true,
                allPublicMethods = true,
            )
        }
    }
}

/**
 * One `reflection` entry of reachability-metadata.json: a type registration, or a dynamic proxy of
 * [type] when [proxy] is set. Only the flags that are set are written.
 */
data class ReflectionEntry(
    val type: String,
    val proxy: Boolean = false,
    val jniAccessible: Boolean = false,
    val unsafeAllocated: Boolean = false,
    val allDeclaredFields: Boolean = false,
    val allPublicFields: Boolean = false,
    val allDeclaredConstructors: Boolean = false,
    val allPublicConstructors: Boolean = false,
    val allDeclaredMethods: Boolean = false,
    val allPublicMethods: Boolean = false,
) {
    /** The flags that are set, by their metadata names, in the order they are written. */
    val flags: List<String>
        get() = listOf(
            "jniAccessible" to jniAccessible,
            "unsafeAllocated" to unsafeAllocated,
            "allDeclaredFields" to allDeclaredFields,
            "allPublicFields" to allPublicFields,
            "allDeclaredConstructors" to allDeclaredConstructors,
            "allPublicConstructors" to allPublicConstructors,
            "allDeclaredMethods" to allDeclaredMethods,
            "allPublicMethods" to allPublicMethods,
        ).filter { it.second }.map { it.first }

    fun toJson(): String {
        val name = JsonOutput.toJson(type)
        val typeJson = if (proxy) "{ \"proxy\": [$name] }" else name
        return (listOf("\"type\": $typeJson") + flags.map { "\"$it\": true" }).joinToString(", ", "{ ", " }")
    }
}
