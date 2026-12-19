package ca.oculair.baken.data.voice.loop

import ca.oculair.baken.data.voice.VoiceError
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoicePort
import ca.oculair.baken.data.voice.loop.machine.LoopInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Moves the microphone between the loop's ear and its other holder ([MicrophoneHandoff]). Used from
 * the loop's processing coroutine, before the ear opens: a claim waits (bounded by the release
 * budget) for the holder to let go. A holder that does not let go in time is an UNRESPONSIVE
 * activation fault: the ear must not open over a microphone that is still taken.
 */
internal class HandoffSupervisor(private val wiring: LoopWiring) {
    /** Takes the microphone for a session; null when it is the ear's. */
    suspend fun claim(): LoopInput? {
        val outcome = runCatching { withTimeoutOrNull(wiring.config.releaseTimeout) { wiring.engines.handoff.release() } }
        val error = outcome.exceptionOrNull()
        if (error is CancellationException) throw error
        if (error != null) return LoopInput.Fault(VoiceError(VoiceErrorCode.ENGINE_FAILED, VoicePort.ACTIVATION))
        return if (outcome.getOrNull() == null) wiring.unresponsive(VoicePort.ACTIVATION) else null
    }

    /** Gives the microphone back; a holder that throws is ignored (it only resumes listening for its phrase). */
    fun reclaim() {
        val error = runCatching { wiring.engines.handoff.reclaim() }.exceptionOrNull()
        if (error is CancellationException) throw error
    }
}
