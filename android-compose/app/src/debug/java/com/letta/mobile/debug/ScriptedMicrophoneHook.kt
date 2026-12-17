package com.letta.mobile.debug

import com.letta.mobile.data.voice.audio.android.MicrophoneDecorator
import com.letta.mobile.debug.scriptedmic.ScriptedMicrophoneDecorator
import javax.inject.Provider

/**
 * The debug build's scripted microphone for voice mode (see [ScriptedMicrophoneDecorator]). The release
 * source set holds a twin with the same name and signature that always answers null, so the shared
 * startup code asks unconditionally and a release build contains none of the scripted-microphone code.
 */
object ScriptedMicrophoneHook : Provider<MicrophoneDecorator?> {
    /** The decorator voice mode puts around its microphone. */
    val decorator: MicrophoneDecorator? = ScriptedMicrophoneDecorator()

    override fun get(): MicrophoneDecorator? = decorator
}
