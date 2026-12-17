package com.letta.mobile.debug.scriptedmic

import android.content.Context
import android.util.Log
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.android.MicrophoneDecorator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** The debug build's [MicrophoneDecorator]: each microphone it wraps plays the armed clip when it is collected, else is the device microphone. */
class ScriptedMicrophoneDecorator : MicrophoneDecorator {
    override fun wrap(context: Context, microphone: AudioFrameSource): AudioFrameSource =
        ArmedMicrophone(
            ScriptedMicrophoneArming(context),
            microphone,
            clips = { name -> ScriptedClips.load(name, context.assets::open) },
            interrupts = { name -> ScriptedClips.loadInterrupt(name, context.assets::open) },
            replyAudible = TelemetryReplyAudible(),
        )
}

/**
 * [device] until a collection finds a clip armed: that collection (and only that one) plays the clip through
 * a [ScriptedMicrophoneSource] in the device microphone's format (its second clip, if it has one, plays once the reply is audible). It reports what the device microphone does
 * about echo, so the call's turn policy is the one a real microphone gets.
 */
internal class ArmedMicrophone(
    private val arming: ScriptedMicrophoneArming,
    private val device: AudioFrameSource,
    private val clips: (String) -> PcmClip?,
    private val interrupts: (String) -> PcmClip? = { null },
    private val replyAudible: ReplyAudible? = null,
) : AudioFrameSource {
    override val format = device.format
    override val echoCancelled: Boolean get() = device.echoCancelled

    override fun frames(): Flow<AudioFrame> = flow {
        val name = withContext(Dispatchers.IO) { arming.claim() }
        val clip = name?.let(clips)
        if (name == null || clip == null) return@flow emitAll(device.frames())
        val interrupt = interrupts(name)
        emitAll(ScriptedMicrophoneSource(name, clip, format, echoCancelled, interrupt, replyAudible) { line -> Log.i(TAG, line) }.frames())
    }

    private companion object {
        const val TAG = "ScriptedMic"
    }
}
