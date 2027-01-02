package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PlaybackProgress
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * A speaker that follows [muted] while it plays: muted, the player writes silence at the audio's
 * own pace ([AudioPlayer.setMuted]), so segments still start and finish when they would have and
 * spoken progress keeps moving.
 */
internal class LivePlayback(private val player: AudioPlayer, private val muted: StateFlow<Boolean>) : AudioPlayer {
    override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) = followingMute {
        player.play(chunks, onLevel)
    }

    override suspend fun playTracked(
        chunks: Flow<PcmChunk>,
        onLevel: (AudioLevel) -> Unit,
        onPlayed: (PlaybackProgress) -> Unit,
    ) = followingMute {
        player.playTracked(chunks, onLevel, onPlayed)
    }

    private suspend fun followingMute(playback: suspend () -> Unit) = coroutineScope {
        val follower = launch(start = CoroutineStart.UNDISPATCHED) { muted.collect { player.setMuted(it) } }
        try {
            playback()
        } finally {
            follower.cancel()
        }
    }

    override fun setMuted(muted: Boolean) = player.setMuted(muted)
}

/**
 * An ear that hears nothing while [muted]: while the microphone is off, [ear] is not collected at
 * all, which releases its recognition pipeline (the device's recogniser, the on-device model, the
 * speech server connection) and keeps every word said then out of voice mode.
 *
 * Nothing the ear says while the switch is turned off reaches the loop: it is no longer collected,
 * so a turn that was open cannot end with words that were never heard. That turn ends at once as an
 * empty end of turn, which the loop closes without sending anything and without waiting for an
 * answer, so what the agent says next is still read aloud. The loop hears an input level of silence
 * instead. The ear opens again when the switch goes back on; [restarted] is told
 * each time, so a new session starts a new spoken progress rather than joining the last one.
 *
 * A turn the ear started without reporting [VoiceEarEvent.SpeechStarted] is started by its first
 * partial words ([turnStarted]): a loop still finishing a reply may not count speech its
 * half-duplex ear heard after the audio ended.
 */
internal class ListeningGate(
    private val ear: VoiceEar,
    private val muted: StateFlow<Boolean>,
    private val turnStarted: () -> Unit = {},
    private val restarted: () -> Unit = {},
) : VoiceEar by ear {
    override fun listen(): Flow<VoiceEarEvent> = channelFlow {
        var inTurn = false
        // Opened for the switch as it is now, then again at every change: a switch already off opens
        // nothing, and one turned off closes what was open before anything else is collected.
        muted.collectLatest { off ->
            if (off) {
                val open = inTurn
                inTurn = false
                silence(open)
            } else {
                forward { event -> inTurn = continuesTurn(inTurn, event) }
            }
        }
    }

    private suspend fun ProducerScope<VoiceEarEvent>.silence(open: Boolean) {
        send(VoiceEarEvent.InputLevel(AudioLevel.Silent))
        if (open) send(VoiceEarEvent.EndOfTurn(VoiceUtterance(VoiceText.Empty)))
    }

    private suspend fun ProducerScope<VoiceEarEvent>.forward(accept: (VoiceEarEvent) -> Unit) {
        restarted()
        ear.listen().collect { event ->
            if (muted.value) return@collect
            accept(event)
            send(event)
        }
    }

    private fun continuesTurn(open: Boolean, event: VoiceEarEvent): Boolean {
        if (event.endsTurn()) return false
        if (open) return true
        if (!event.starts()) return false
        turnStarted()
        return true
    }

    private fun VoiceEarEvent.starts() = this == VoiceEarEvent.SpeechStarted || this is VoiceEarEvent.PartialTranscript

    private fun VoiceEarEvent.endsTurn() = this is VoiceEarEvent.EndOfTurn || this is VoiceEarEvent.Failed
}
