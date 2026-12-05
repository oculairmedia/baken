package com.letta.mobile.data.voice.loop

/**
 * Who else holds the microphone while the loop is at rest, and how it lets go: the wake-word
 * listener listens on frames of its own while no session runs, and a session's ear needs the device.
 * The loop asks for the microphone when it leaves rest and gives it back when it returns to rest
 * ([com.letta.mobile.data.voice.loop.machine.LoopEffect.ClaimMicrophone],
 * [com.letta.mobile.data.voice.loop.machine.LoopEffect.ReturnMicrophone]); it never moves between turns
 * of one session. A holder that shares its capture with the ear (see
 * [com.letta.mobile.data.voice.pipeline.wake.SharedMicrophone]) hands over without ever closing the
 * device, so the words said right after the wake phrase are not lost to a reopen.
 */
interface MicrophoneHandoff {
    /**
     * A session is about to open its ear: the holder stops listening and suspends until it has let
     * go (the loop bounds the wait by its release budget and reports the holder UNRESPONSIVE past it).
     */
    suspend fun release()

    /** The loop is back at rest with its ear closed: the holder may listen again. Idempotent. */
    fun reclaim()

    /** Shared handoffs. */
    companion object {
        /** Nobody else holds the microphone. */
        val None: MicrophoneHandoff = object : MicrophoneHandoff {
            override suspend fun release() = Unit

            override fun reclaim() = Unit
        }
    }
}
