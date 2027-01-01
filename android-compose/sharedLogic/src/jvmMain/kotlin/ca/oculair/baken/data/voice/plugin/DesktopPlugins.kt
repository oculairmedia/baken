package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Role

import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import java.io.File
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary

/** Use the packaged library only, never a DLL from the current directory. */
fun loadDesktopSpeech() = probeLibraries(Role.LISTENING, true)

/** Exercise the packaged JNI dependencies and physical-memory query without downloading weights. */
fun probeDesktopRecognition(): String {
    probeLibraries(Role.LISTENING, false)
    val memory = desktopMemory()
    check(memory.total > 0 && memory.available in 1L..memory.total)
    return "loaded, available ${memory.available} of ${memory.total} bytes"
}

/** Exercise every packaged synthesizer in the installed native image. */
fun probeDesktopSynthesis() = probeLibraries(Role.SPEAKING, false)

private fun probeLibraries(role: Role, immediate: Boolean) {
    builtInEngines.filter { it.manifest.kind == role && it.native.immediate == immediate }
        .flatMap { it.native.libraries }.distinct().forEach(::loadSpeechLibrary)
}

private fun loadSpeechLibrary(name: String) {
    val root = checkNotNull(System.getProperty("compose.application.resources.dir"))
    System.load(File(root, System.mapLibraryName(name)).absolutePath)
}

/** Catalog for supported desktop processes. */
fun desktopPlugins(setup: VoiceSetupStore): SpeechPlugins =
    desktopPlugins(setup, System.getProperty("os.name"), System.getProperty("os.arch"))

internal fun desktopPlugins(setup: VoiceSetupStore, os: String, arch: String): SpeechPlugins {
    val supported = (os.startsWith("Windows") || os == "Linux") && arch in setOf("amd64", "x86_64")
    val root = File(System.getProperty("user.home"), ".baken/speech")
    return SpeechHost(root, supported, ::desktopMemory).plugins(setup, processLibraries)
}

/** Avoid JVM management extensions, which native-image may omit. */
private fun desktopMemory(): SpeechMemory = try {
    if (System.getProperty("os.name") == "Linux") linuxMemory() else windowsMemory()
} catch (_: java.io.IOException) {
    SpeechMemory(0, 0)
} catch (_: LinkageError) {
    SpeechMemory(0, 0)
}

private fun linuxMemory(): SpeechMemory {
    val lines = File("/proc/meminfo").readLines()
    fun bytes(key: String) = lines.firstOrNull { it.startsWith("$key:") }
        ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()?.times(1024L) ?: 0L
    return SpeechMemory(bytes("MemTotal"), bytes("MemAvailable"))
}

/** Registered explicitly as a JNA proxy in the desktop native image. */
internal interface SpeechKernel32 : StdCallLibrary {
    @Suppress("FunctionNaming")
    fun GlobalMemoryStatusEx(status: Pointer): Int
}

private val kernel32 by lazy { Native.load("kernel32", SpeechKernel32::class.java) }

/** MEMORYSTATUSEX: ullAvailPhys includes standby, free and zero lists, not virtual commit. */
private fun windowsMemory(): SpeechMemory = Memory(64).use { status ->
    status.setInt(0, 64)
    if (kernel32.GlobalMemoryStatusEx(status) == 0) SpeechMemory(0, 0)
    else SpeechMemory(status.getLong(8), status.getLong(16))
}

private val processLibraries = SpeechLibraries(::loadSpeechLibrary)
