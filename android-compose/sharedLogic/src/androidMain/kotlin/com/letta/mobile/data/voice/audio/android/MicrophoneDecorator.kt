package com.letta.mobile.data.voice.audio.android

import android.content.Context
import com.letta.mobile.data.voice.audio.AudioFrameSource

/**
 * A wrapper around the device microphone that [AndroidVoiceAudio] applies to every microphone it
 * creates. It is the one seam for a debug build's scripted microphone: shipping builds never supply
 * one, so they hand out the device microphone itself. The seam reads no file and takes no outside
 * input; whatever a decorator does is its own, and only a debug build compiles one.
 */
fun interface MicrophoneDecorator {
    /**
     * The microphone to use in place of [microphone], which is the device microphone for the format
     * asked for; creating it opens nothing. [context] is the application context.
     */
    fun wrap(context: Context, microphone: AudioFrameSource): AudioFrameSource
}
