package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PlaybackProgress
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.Channel
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceMouth
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import kotlinx.coroutines.launch

/**
 * A speaker that follows [muted] while it plays: muted, the player writes silence at the audio's
 * own pace ([AudioPlayer.setMuted]), so segments still start and finish when they would have and
 * spoken progress keeps moving.
 */
internal class LivePlayback(private val player: AudioPlayer, private val muted: StateFlow<Boolean>) : AudioPlayer {
    override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) = coroutineScope {
        val follower = launch(start = CoroutineStart.UNDISPATCHED) { muted.collect { player.setMuted(it) } }
        try {
            player.play(chunks, onLevel)
        } finally {
            follower.cancel()
        }
    }

    override suspend fun playTracked(
        chunks: Flow<PcmChunk>,
        onLevel: (AudioLevel) -> Unit,
        onPlayed: (PlaybackProgress) -> Unit,
    ) = coroutineScope {
        val follower = launch(start = CoroutineStart.UNDISPATCHED) { muted.collect { player.setMuted(it) } }
        try {
            player.playTracked(chunks, onLevel, onPlayed)
        } finally {
            follower.cancel()
        }
    }

    override fun setMuted(muted: Boolean) = player.setMuted(muted)
}

/** Cancelling collection releases the recognition pipeline before it can restart. */
internal class ListeningGate(
    private val ear: VoiceEar,
    private val muted: StateFlow<Boolean>,
    private val turnStarted: () -> Unit,
) : VoiceEar by ear {
    override fun listen(): Flow<VoiceEarEvent> = channelFlow {
        var started = false
        muted.collectLatest { off ->
            if (off) {
                send(VoiceEarEvent.InputLevel(AudioLevel.Silent))
                if (started) send(VoiceEarEvent.EndOfTurn(VoiceUtterance(VoiceText(""))))
                started = false
            } else {
                ear.listen().collect { event ->
                    if (muted.value) return@collect
                    if (!started && event.starts()) turnStarted()
                    started = (started || event.starts()) && event !is VoiceEarEvent.EndOfTurn && event !is VoiceEarEvent.Failed
                    send(event)
                }
            }
        }
    }

    private fun VoiceEarEvent.starts() = this == VoiceEarEvent.SpeechStarted || this is VoiceEarEvent.PartialTranscript
}

/** A skipped sentence still retires its loop ticket, without ever entering synthesis. */
internal class SpeechGate(private val mouth: VoiceMouth, private val muted: StateFlow<Boolean>) : VoiceMouth {
    private val pending = MutableStateFlow(emptySet<SpeechSegmentId>())
    private val skipped = Channel<SpeechSegmentId>(Channel.UNLIMITED)

    override fun speak(segment: SpeechSegment) {
        if (muted.value) {
            skipped.trySend(segment.id)
        } else {
            pending.update { it + segment.id }
            mouth.speak(segment)
        }
    }

    override fun flush() {
        if (!muted.value) mouth.flush()
    }

    override suspend fun stop() {
        pending.value = emptySet()
        mouth.stop()
    }

    override val events: Flow<VoiceMouthEvent> = channelFlow {
        launch { for (id in skipped) send(VoiceMouthEvent.Finished(id)) }
        launch {
            muted.collect { off ->
                if (off && pending.value.isNotEmpty()) {
                    val cancelled = pending.value
                    stop()
                    cancelled.forEach { send(VoiceMouthEvent.Finished(it)) }
                }
            }
        }
        mouth.events.collect { event ->
            if (event is VoiceMouthEvent.Finished) pending.update { it - event.id }
            send(event)
        }
    }
}
