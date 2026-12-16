package com.letta.mobile.debug

import com.letta.mobile.data.voice.audio.android.MicrophoneDecorator

/**
 * The release twin of the debug build's scripted microphone hook: there is none, so voice mode keeps the
 * device microphone. It reads no file and takes no input.
 */
object ScriptedMicrophoneHook {
    /** Always null in a release build: voice mode keeps the device microphone. */
    val decorator: MicrophoneDecorator? = null
}
