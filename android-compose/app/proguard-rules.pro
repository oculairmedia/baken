# Letta Mobile ProGuard Rules
# Last audited: letta-mobile-o7ob.2.3

# ---------------------------------------------------------------------------
# Data model serialization (kotlinx.serialization)
# Keep fields and constructors for all data models.
# ---------------------------------------------------------------------------
-keepclassmembers class ca.oculair.baken.data.model.** {
    <fields>;
    <init>(...);
}

# ---------------------------------------------------------------------------
# Kotlin reflection metadata
# Required for kotlinx.serialization and Hilt.
# ---------------------------------------------------------------------------
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes Exceptions
-keepattributes InnerClasses,EnclosingMethod

# ---------------------------------------------------------------------------
# Retrofit (interface method signatures must survive shrinker)
# ---------------------------------------------------------------------------
-dontwarn retrofit2.**
-keepclassmembernames,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}

# ---------------------------------------------------------------------------
# letta-mobile-by4vm.88: session-scoped repositories are java.lang.reflect.Proxy
# instances over these interfaces (SessionForwarding.kt). R8 assumes it sees every
# implementer of an interface, so without a full keep it (a) devirtualised calls on
# IAgentRepository into a cast to its one visible implementer, CachedAgentRepository
# ("$Proxy2 cannot be cast"), (b) renamed or removed methods that
# SessionScopedInvocationHandler matches by name against Class.getMethods()
# ("ie6 has no methods [checkpointAndRestoreConfig]"). Either one fails app start in
# minified builds (perf-gate red on main 81787e1cb: "Target package ... is not running").
# ---------------------------------------------------------------------------
-keep interface ca.oculair.baken.data.repository.api.I*Repository {
    <methods>;
}

# letta-mobile-by4vm.15: feature-chat's UnboundTimelineWriter is a Proxy over this interface
# (the writer a send pipeline holds while no runtime is captured) and answers by method name.
-keep interface ca.oculair.baken.data.timeline.api.TimelineExternalTransportWriter {
    <methods>;
}

# ---------------------------------------------------------------------------
# OkHttp — keep public API + TLS internals; let R8 shrink implementation.
# The blanket `keep class okhttp3.** { *; }` prevented R8 from eliminating
# dead OkHttp code (~300 kB of bytecode in practice).
# ---------------------------------------------------------------------------
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.internal.publicsuffix.PublicSuffixDatabase { *; }
-keepnames class okhttp3.internal.** { *; }
-keepclassmembers class okhttp3.** {
    public protected *;
}
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }

# ---------------------------------------------------------------------------
# Ktor — keep plugin/engine entrypoints; internal implementation is shrinkable.
# Previously `keep class io.ktor.** { *; }` kept all ~2MB of Ktor bytecode.
# ---------------------------------------------------------------------------
-dontwarn io.ktor.**
-keep class io.ktor.client.HttpClient { *; }
-keep class io.ktor.client.engine.** { *; }
-keep class io.ktor.client.plugins.** { *; }
-keep class io.ktor.serialization.** { *; }
# Ktor 2+ renamed HttpClientFeature → HttpClientPlugin; keep both shapes via dontwarn.
-dontwarn io.ktor.client.features.**
-keepclassmembers class * extends io.ktor.client.plugins.HttpClientPlugin { *; }

# ---------------------------------------------------------------------------
# Hilt / Dagger — generated component classes must survive renaming.
# ---------------------------------------------------------------------------
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep @dagger.hilt.android.lifecycle.HiltViewModel class * extends androidx.lifecycle.ViewModel { *; }

# ---------------------------------------------------------------------------
# Compose — AGP ships built-in Compose R8 rules since AGP 7.x.
# We only need to suppress dontwarn for internal APIs our own code touches.
# The old `keep class androidx.compose.** { *; }` blocked ALL Compose shrinking.
# ---------------------------------------------------------------------------
-dontwarn androidx.compose.**

# ---------------------------------------------------------------------------
# Coil 3 — keep loader factory and decoder registrations; let R8 shrink internals.
# ---------------------------------------------------------------------------
-dontwarn coil3.**
-keep class coil3.SingletonImageLoader$Factory { *; }
-keep class coil3.ImageLoader { *; }
-keep class coil3.decode.** { *; }
-keep class coil3.fetch.** { *; }
-keep class coil3.network.** { *; }

# ---------------------------------------------------------------------------
# ViewModels — keep all ViewModel subclasses (Hilt rule above handles @HiltViewModel;
# this catches any non-Hilt ViewModel that might be instantiated reflectively).
# ---------------------------------------------------------------------------
-keep class * extends androidx.lifecycle.ViewModel { *; }

# ---------------------------------------------------------------------------
# Enums
# ---------------------------------------------------------------------------
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ---------------------------------------------------------------------------
# Navigation type-safe routes (kotlinx.serialization)
# ---------------------------------------------------------------------------
-keepclassmembers class ca.oculair.baken.ui.navigation.** {
    <fields>;
    <init>(...);
}

# ---------------------------------------------------------------------------
# Netty (pulled in by Ktor server engine — suppress don't-warn only)
# ---------------------------------------------------------------------------
-dontwarn reactor.blockhound.**
-dontwarn io.netty.internal.tcnative.**
-dontwarn org.apache.log4j.**
-dontwarn org.apache.logging.**
-dontwarn org.slf4j.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.aayushatharva.brotli4j.**
-dontwarn com.jcraft.jzlib.**
-dontwarn com.ning.compress.**
-dontwarn com.oracle.svm.core.**
-dontwarn lzma.sdk.**
-dontwarn net.jpountz.**
-dontwarn sun.security.ssl.**
-dontwarn jdk.jfr.**
-dontwarn java.lang.foreign.**

# ---------------------------------------------------------------------------
# Remove verbose logging in release builds.
# Log.w and Log.e are kept so warnings and errors still surface in crash tools.
# ---------------------------------------------------------------------------
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# ---------------------------------------------------------------------------
# Embedded LettaCode runtime — JNI native bridge (letta-mobile-esoaw).
# NativeLettaCodeNodeBridge has @JvmStatic companion callbacks
# (onNativeStdoutLine/onNativeStderrLine) invoked FROM native code via JNI,
# plus external native methods (nativeStart/nativeWriteStdin/nativeStop).
# R8 sees no Kotlin-side caller of the onNative* callbacks and strips/renames
# them, so the native lib's JNI lookup fails -> NoSuchMethodError -> SIGABRT
# on launch (release/minified only; debug works). DO NOT REMOVE these keeps —
# removing them crashes every production user on app open.
-keep class ca.oculair.baken.runtime.local.NativeLettaCodeNodeBridge { *; }
-keepclassmembers class ca.oculair.baken.runtime.local.NativeLettaCodeNodeBridge {
    public static *** onNativeStdoutLine(java.lang.String);
    public static *** onNativeStderrLine(java.lang.String);
}
# Keep any native method declarations in the runtime.local package (JNI side
# resolves these by name+signature too).
-keepclasseswithmembernames class ca.oculair.baken.runtime.local.** {
    native <methods>;
}

# ---------------------------------------------------------------------------
# Native bindings (JNA, the Iroh and Rust core UniFFI bindings, Automerge JNI) are kept by
# :sharedLogic's consumer rules, sharedLogic/native-bindings.pro, generated from build-logic's
# NativeBindingSurface: the one declaration that also drives the desktop native image's metadata.
# Add a binding there, never here. Without those rules a release build loses the Iroh transport
# (production v0.16.0: "Can't obtain peer field ID for class com.sun.jna.Pointer").

# LiteRT-LM JNI resolves callback methods and result constructors by name.
-keep class com.google.ai.edge.litertlm.LiteRtLmJni** { *; }
-keep class com.google.ai.edge.litertlm.LiteRtLmJniException { *; }

# JNI binds by class and method name. Preserve callback implementations through their shared marker.
-keepclasseswithmembers,includedescriptorclasses class ca.oculair.baken.data.voice.plugin.** { native <methods>; }
-keep interface * extends ca.oculair.baken.data.voice.plugin.runtime.SpeechCallback { *; }
-keepclassmembers class * implements ca.oculair.baken.data.voice.plugin.runtime.SpeechCallback { *; }
