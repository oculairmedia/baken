package com.letta.mobile.nativebinding

/**
 * Renders the Android R8 keep rules for [NativeBindingSurface]. The output is committed as the
 * consumer keep rules of the module that owns the bindings (`sharedLogic/native-bindings.pro`), so
 * every app that depends on it inherits them; `NativeBindingKeepRulesTest` fails when the committed
 * file and this rendering differ. Regenerate with `./gradlew :sharedLogic:generateNativeBindingKeepRules`.
 */
object R8KeepRules {
    fun render(surface: BindingSurface = NativeBindingSurface): String = buildString {
        appendLine("# GENERATED from build-logic NativeBindingSurface. Do not edit by hand.")
        appendLine("# Regenerate: ./gradlew :sharedLogic:generateNativeBindingKeepRules")
        appendLine("#")
        appendLine("# Native code reaches these classes by name (JNA field and method lookups, JNI).")
        appendLine("# R8 renaming them breaks release builds only, at the first call across the binding.")
        appendLine()
        appendLine("# Any Structure, Callback or Library, wherever it is declared: JNA maps Structure")
        appendLine("# fields into the native layout by name and order, creates Structures through their")
        appendLine("# constructors, finds a Callback's method by reflection and binds Library methods to")
        appendLine("# native symbols by name.")
        appendLine("-keepclassmembers class * extends ${NativeBindingSurface.JNA_STRUCTURE} {")
        appendLine("    <fields>;")
        appendLine("    <init>(...);")
        appendLine("}")
        appendLine("-keep class * implements ${NativeBindingSurface.JNA_CALLBACK} { *; }")
        appendLine("-keep interface * extends ${NativeBindingSurface.JNA_LIBRARY} { *; }")
        appendLine("# JNA creates NativeMapped values (handles, Win32 integer types) through their no-argument constructor.")
        appendLine("-keepclassmembers class * implements ${NativeBindingSurface.JNA_NATIVE_MAPPED} {")
        appendLine("    <init>();")
        appendLine("}")
        for (binding in surface.bindingsFor(NativeTarget.ANDROID)) {
            appendLine()
            appendLine("# ${binding.name}: ${binding.why}")
            val wildcard = if (binding.subpackages) "**" else "*"
            for (pkg in binding.packages) {
                appendLine("-dontwarn $pkg.$wildcard")
                appendLine("-keep class $pkg.$wildcard { *; }")
                appendLine("-keepclassmembers class $pkg.$wildcard {")
                appendLine("    <fields>;")
                appendLine("    native <methods>;")
                appendLine("}")
            }
            for (cls in binding.classes) {
                appendLine("-keep class $cls { *; }")
                appendLine("-keep class $cls$* { *; }")
            }
        }
    }

    /**
     * Whether the rendered rules keep [className], which extends or implements [jnaSupertypes] (the
     * JNA supertypes it has, possibly none). Mirrors the rules above for the coverage contract.
     */
    fun keeps(className: String, jnaSupertypes: Set<String>, surface: BindingSurface = NativeBindingSurface): Boolean =
        jnaSupertypes.any { it in surface.jnaSupertypes } ||
            surface.bindingsFor(NativeTarget.ANDROID).any { it.covers(className) }
}
