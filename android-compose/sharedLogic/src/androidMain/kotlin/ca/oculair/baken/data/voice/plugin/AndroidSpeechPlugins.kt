package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.runtime.SpeechMemory
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import android.os.Build
import android.os.Process
import android.content.Context
import ca.oculair.baken.data.voice.audio.android.clientstore.speechModelCache

/** Android model storage and process ABI. */
fun androidPlugins(context: Context, setup: VoiceSetupStore): SpeechPlugins {
    val supported = Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a"
    val manager = context.applicationContext.getSystemService(android.app.ActivityManager::class.java)
    val memory = {
        val info = android.app.ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        SpeechMemory(info.totalMem, if (info.lowMemory) 0L else info.availMem - info.threshold)
    }
    return SpeechHost(speechModelCache(context), supported, memory).plugins(setup, processLibraries)
}

private val processLibraries = SpeechLibraries(System::loadLibrary)
