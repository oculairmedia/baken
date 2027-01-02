package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceMouth
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A mouth that generates nothing while read aloud is off: a sentence offered then is retired as
 * [VoiceMouthEvent.Finished] without reaching [mouth], so no synthesis is requested, the loop's
 * segment is accounted for as if it had played, and the reply ends as it would have. Nothing
 * outstanding is left behind and no segment is reported twice.
 *
 * Turning read aloud off while sentences play stops [mouth] at once: every sentence it still has
 * (the one playing and the queued ones) is reported finished exactly once, in the order it was
 * handed over, and the events of those sentences are dropped when they arrive later. A segment
 * that [stop] dropped reports nothing, as a mouth's own dropped segments do. Turning it back on
 * lets the next sentence play, in order, never two at once.
 */
internal class SpokenSilence(
    private val mouth: VoiceMouth,
    private val muted: StateFlow<Boolean>,
) : VoiceMouth {
    /** The segments [mouth] was handed and whose end has not been reported yet, in the order they were handed over. */
    private val playing = MutableStateFlow<List<SpeechSegmentId>>(emptyList())

    /** The segments given up on (silenced or stopped): their late events must not be reported again. */
    private val retired = mutableSetOf<SpeechSegmentId>()

    // overflow: one end per segment silenced, reported in the order they were given up on; never dropped.
    private val silenced = Channel<SpeechSegmentId>(Channel.UNLIMITED)

    override fun speak(segment: SpeechSegment) {
        if (segment.id in retired) return
        if (muted.value) {
            retired += segment.id
            silenced.trySend(segment.id)
            return
        }
        playing.value = playing.value + segment.id
        mouth.speak(segment)
    }

    override fun flush() {
        if (!muted.value) mouth.flush()
    }

    override suspend fun stop() {
        val dropped = playing.value
        playing.value = emptyList()
        retired += dropped
        mouth.stop()
    }

    override val events: Flow<VoiceMouthEvent> = channelFlow {
        val reported = launch {
            for (id in silenced) send(VoiceMouthEvent.Finished(id))
        }
        val stopped = launch {
            muted.collect { off ->
                if (!off) return@collect
                val silenced = playing.value
                if (silenced.isEmpty()) return@collect
                playing.value = emptyList()
                retired += silenced
                mouth.stop()
                silenced.forEach { send(VoiceMouthEvent.Finished(it)) }
            }
        }
        try {
            mouth.events.collect { event ->
                val segment = event.segment
                if (segment == null) {
                    send(event)
                    return@collect
                }
                if (event is VoiceMouthEvent.Finished) playing.update { it - segment }
                if (segment in retired) return@collect
                send(event)
            }
        } finally {
            // The flow ends with its collection: a switch follower that outlived it would keep stopping the mouth.
            stopped.cancel()
            reported.cancel()
        }
    }
}

/** The segment this event is about; null for the output level, which is about no segment. */
internal val VoiceMouthEvent.segment: SpeechSegmentId? get() = when (this) {
    is VoiceMouthEvent.Started -> id
    is VoiceMouthEvent.Finished -> id
    is VoiceMouthEvent.Failed -> id
    is VoiceMouthEvent.OutputLevel -> null
}
