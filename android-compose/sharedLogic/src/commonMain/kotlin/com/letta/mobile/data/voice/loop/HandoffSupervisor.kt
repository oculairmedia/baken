package com.letta.mobile.data.voice.loop

import com.letta.mobile.data.voice.VoiceError
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoicePort
import com.letta.mobile.data.voice.engine.EarSeed
import com.letta.mobile.data.voice.loop.machine.LoopInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Moves the microphone between the loop's ear and its other holder ([MicrophoneHandoff]). Used from
 * the loop's processing coroutine, with the ear closed: a claim waits (bounded by the release
 * budget) for the holder to let go, then hands the audio the holder heard after its wake phrase to
 * the ear ([com.letta.mobile.data.voice.engine.VoiceEar.seed]) before it opens, so the words said
 * right after the phrase are heard. A holder that does not let go in time is an UNRESPONSIVE
 * activation fault: the ear must not open over a microphone that is still taken.
 */
internal class HandoffSupervisor(private val wiring: LoopWiring) {
    /** Takes the microphone for a session; null when it is the ear's. */
    suspend fun claim(): LoopInput? {
        var seed: EarSeed? = null
        val outcome = runCatching { withTimeoutOrNull(wiring.config.releaseTimeout) { seed = wiring.engines.handoff.release() } }
        val error = outcome.exceptionOrNull()
        if (error is CancellationException) throw error
        if (error != null) return LoopInput.Fault(VoiceError(VoiceErrorCode.ENGINE_FAILED, VoicePort.ACTIVATION))
        if (outcome.getOrNull() == null) return wiring.unresponsive(VoicePort.ACTIVATION)
        val heard = seed ?: return null
        return wiring.call(VoicePort.EAR) { wiring.engines.ear.seed(heard) }
    }

    /** Gives the microphone back; a holder that throws is ignored (it only resumes listening for its phrase). */
    fun reclaim() {
        val error = runCatching { wiring.engines.handoff.reclaim() }.exceptionOrNull()
        if (error is CancellationException) throw error
    }
}
