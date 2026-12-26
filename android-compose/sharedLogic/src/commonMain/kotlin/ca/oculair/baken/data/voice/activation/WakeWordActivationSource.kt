package ca.oculair.baken.data.voice.activation

import ca.oculair.baken.data.voice.VoiceError
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoicePort
import ca.oculair.baken.data.voice.wake.WakeWordEvent
import ca.oculair.baken.data.voice.wake.WakeWordHit
import ca.oculair.baken.data.voice.wake.WakeWordListener
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull

/**
 * The wake word as an activation source: an accepted detection from [listener] activates the loop;
 * an unavailable listener (no engine, missing assets, a failed engine), or a frame source that ended
 * by itself, degrades to a notice and the loop keeps working with push-to-talk and tap. Collecting [events] starts the listener; cancelling
 * stops it and releases the microphone. [onDetected] sees the accepted hit itself, so whoever hands the
 * microphone to the ear can start the pre-roll at [WakeWordHit.position].
 */
internal class WakeWordActivationSource(
    private val listener: WakeWordListener,
    /** Told of each accepted hit (which phrase, where in the capture it ended) just before the loop is activated. */
    private val onDetected: (WakeWordHit) -> Unit = {},
) : VoiceActivationSource {
    override val events: Flow<VoiceActivationEvent> = listener.events.mapNotNull(::toActivation)

    private val ended = VoiceError(VoiceErrorCode.UNAVAILABLE, VoicePort.ACTIVATION)

    private fun toActivation(event: WakeWordEvent): VoiceActivationEvent? = when (event) {
        is WakeWordEvent.Detected -> {
            onDetected(event.hit)
            VoiceActivationEvent.Activated(VoiceActivationKind.WAKE_WORD)
        }
        is WakeWordEvent.Unavailable -> VoiceActivationEvent.Degraded(VoiceActivationKind.WAKE_WORD, event.error)
        WakeWordEvent.Stopped -> VoiceActivationEvent.Degraded(VoiceActivationKind.WAKE_WORD, ended)
        else -> null
    }
}
