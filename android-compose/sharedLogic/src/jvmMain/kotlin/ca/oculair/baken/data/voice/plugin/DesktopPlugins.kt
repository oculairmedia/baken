package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.session.VoiceSetupStore
import java.io.File

/** Use the packaged library only, never a DLL from the current directory. */
fun loadDesktopSpeech() {
    val root = checkNotNull(System.getProperty("compose.application.resources.dir"))
    System.load(File(root, System.mapLibraryName("miskal")).absolutePath)
}

/** Catalog for supported desktop processes. */
fun desktopPlugins(setup: VoiceSetupStore): SpeechPlugins =
    desktopPlugins(setup, System.getProperty("os.name"), System.getProperty("os.arch"))

internal fun desktopPlugins(setup: VoiceSetupStore, os: String, arch: String): SpeechPlugins {
    val supported = (os.startsWith("Windows") || os == "Linux") && arch in setOf("amd64", "x86_64")
    return plugins(File(System.getProperty("user.home"), ".baken/speech"), supported, setup, load = ::loadDesktopSpeech)
}
