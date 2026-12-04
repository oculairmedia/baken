# GENERATED from build-logic NativeBindingSurface. Do not edit by hand.
# Regenerate: ./gradlew :sharedLogic:generateNativeBindingKeepRules
#
# Native code reaches these classes by name (JNA field and method lookups, JNI).
# R8 renaming them breaks release builds only, at the first call across the binding.

# Any Structure, Callback or Library, wherever it is declared: JNA maps Structure
# fields into the native layout by name and order, creates Structures through their
# constructors, finds a Callback's method by reflection and binds Library methods to
# native symbols by name.
-keepclassmembers class * extends com.sun.jna.Structure {
    <fields>;
    <init>(...);
}
-keep class * implements com.sun.jna.Callback { *; }
-keep interface * extends com.sun.jna.Library { *; }
# JNA creates NativeMapped values (handles, Win32 integer types) through their no-argument constructor.
-keepclassmembers class * implements com.sun.jna.NativeMapped {
    <init>();
}

# jna: JNA's native initIDs() looks up Pointer.peer and Structure fields by name. Renamed by R8, class-init of every JNA binding fails (production v0.16.0, Iroh).
-dontwarn com.sun.jna.**
-keep class com.sun.jna.** { *; }
-keepclassmembers class com.sun.jna.** {
    <fields>;
    native <methods>;
}

# iroh: UniFFI binding for Iroh (libiroh_ffi): RustBuffer, RustCallStatus, callback vtables and their by-value forms are JNA Structures written by field name.
-dontwarn computer.iroh.**
-keep class computer.iroh.** { *; }
-keepclassmembers class computer.iroh.** {
    <fields>;
    native <methods>;
}

# baken-core: UniFFI binding for the Rust core (libbaken_core): JNA Structures written by field name and native methods registered by name.
-dontwarn com.letta.mobile.core.ffi.**
-keep class com.letta.mobile.core.ffi.** { *; }
-keepclassmembers class com.letta.mobile.core.ffi.** {
    <fields>;
    native <methods>;
}

# automerge: Automerge JNI resolves repository pointers, result variants and callbacks by Java name; its native libraries come with no keep rules or native-image metadata.
-dontwarn org.automerge.**
-keep class org.automerge.** { *; }
-keepclassmembers class org.automerge.** {
    <fields>;
    native <methods>;
}
