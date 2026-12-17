package com.letta.mobile.debug.scriptedmic

import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * A microphone that plays [clip] in real time, then silence for as long as it is collected: a live call
 * never sees its microphone close mid-call. Collecting starts the clip from its first sample; cancelling
 * stops it at once (nothing is held, so the collection ends as soon as it is cancelled). [report] gets one
 * line when the clip starts and one when its last sample has been handed on; the lines name the clip and
 * counts only, never samples.
 *
 * With an [interrupt] clip and a [replyAudible] signal the source also holds a second clip back: the silence after
 * [clip] lasts until the reply is audible on the phone, then [interrupt] plays once, from its first sample, followed
 * by silence again. A reply that becomes audible while [clip] is still playing is acted on when [clip] has ended.
 */
class ScriptedMicrophoneSource(
    private val clipName: String,
    clip: PcmClip,
    override val format: AudioFrameFormat,
    override val echoCancelled: Boolean,
    interrupt: PcmClip? = null,
    private val replyAudible: ReplyAudible? = null,
    private val report: (String) -> Unit,
) : AudioFrameSource {
    private val pcm: ShortArray = PcmConversion.to(clip, format)
    private val interruptPcm: ShortArray? = interrupt?.let { PcmConversion.to(it, format) }

    override fun frames(): Flow<AudioFrame> = flow {
        val period = (format.frameSamples.toDouble() / format.sampleRateHz).seconds
        report("clip.played name=$clipName sampleRateHz=${format.sampleRateHz} samples=${pcm.size / format.channels}")
        coroutineScope {
            val replyHeard = AtomicBoolean(false)
            if (interruptPcm != null && replyAudible != null) {
                launch {
                    replyAudible.await()
                    report("trigger.fired name=$clipName reason=live.firstRendered")
                    replyHeard.set(true)
                }
            }
            var current = pcm
            var offset = 0
            var position = 0L
            var interrupted = false
            while (true) {
                delay(period)
                if (!interrupted && interruptPcm != null && offset >= current.size && replyHeard.get()) {
                    interrupted = true
                    current = interruptPcm
                    offset = 0
                    report("clip.interrupt.played name=$clipName samples=${current.size / format.channels}")
                }
                val frame = ShortArray(format.samplesPerFrame)
                if (offset < current.size) {
                    val count = minOf(frame.size, current.size - offset)
                    current.copyInto(frame, 0, offset, offset + count)
                    offset += count
                    if (offset == current.size) report("${if (interrupted) "clip.interrupt.ended" else "clip.ended"} name=$clipName")
                }
                emit(AudioFrame(frame, SamplePosition(position)))
                position += format.frameSamples
            }
        }
    }
}
