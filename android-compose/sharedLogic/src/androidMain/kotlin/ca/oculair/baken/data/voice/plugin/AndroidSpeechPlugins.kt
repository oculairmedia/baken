package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.session.VoiceSetupStore
import android.os.Build
import android.os.Process
import android.content.Context
import ca.oculair.baken.data.voice.audio.android.clientstore.speechModelCache

/** Android model storage and process ABI. */
fun androidPlugins(context: Context, setup: VoiceSetupStore): SpeechPlugins {
    val supported = Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a"
    return plugins(speechModelCache(context), supported, setup) { System.loadLibrary("miskal") }
}
