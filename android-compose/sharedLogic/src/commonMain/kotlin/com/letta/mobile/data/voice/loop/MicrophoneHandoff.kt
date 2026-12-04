package com.letta.mobile.data.voice.loop

import com.letta.mobile.data.voice.engine.EarSeed

/**
 * Who else holds the microphone while the loop is at rest, and how it lets go: the wake-word
 * listener listens on its own frames while no session runs, and a session's ear needs the device.
 * One microphone cannot serve both, so the loop asks for it when it leaves rest and gives it back
 * when it returns to rest ([com.letta.mobile.data.voice.loop.machine.LoopEffect.ClaimMicrophone],
 * [com.letta.mobile.data.voice.loop.machine.LoopEffect.ReturnMicrophone]); it never moves between
 * turns of one session.
 */
interface MicrophoneHandoff {
    /**
     * A session is about to open its ear: the holder stops listening and suspends until the device is
     * released (the loop bounds the wait by its release budget and goes on without the seed past
     * it). Returns the audio the holder heard after the wake phrase that started this session,
     * from the phrase's end, so the ear does not clip the words said right after it; null when the
     * session was not started by a wake phrase.
     */
    suspend fun release(): EarSeed?

    /** The loop is back at rest with its ear closed: the holder may listen again. Idempotent. */
    fun reclaim()

    /** Shared handoffs. */
    companion object {
        /** Nobody else holds the microphone. */
        val None: MicrophoneHandoff = object : MicrophoneHandoff {
            override suspend fun release(): EarSeed? = null

            override fun reclaim() = Unit
        }
    }
}
