package ca.oculair.baken.data.voice.plugin.runtime

internal class SpeechMemory(val total: Long, val available: Long)

/** Total RAM is in bytes, working set in MiB. Dependencies precede JNI. */
internal data class NativeRequirements(
    val libraries: List<String>,
    val total: Long = 0,
    val peak: Long = 0,
    val immediate: Boolean = false,
    val cpu: () -> Boolean = { true },
)

/** R8 retains callback interfaces implemented by native audio adapters. */
internal interface SpeechCallback

/** JNI classes and platform exceptions to the default list of packaged libraries. */
internal class Packaging(
    val bindings: List<Class<*>>,
    val suppliedByAndroid: Set<String> = emptySet(),
    val desktopOnly: List<String> = emptyList(),
)
