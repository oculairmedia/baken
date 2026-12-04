package com.letta.mobile.data.voice.session.choice

import com.letta.mobile.data.voice.activation.VoiceActivationEvent
import kotlinx.coroutines.flow.Flow

/**
 * The wake phrase as the voice controller sees it: what it asks of voice mode while idle, an
 * opt-in switch, and giving the microphone back. The controller starts a session on an
 * [VoiceActivationEvent.Activated] when none runs (or activates the idle loop of a running one); the
 * microphone moves to the session's ear and back through the loop's own handoff.
 */
interface WakeActivations {
    /** What the wake phrase asks of voice mode; hot while it is listening, silent while a session holds the microphone. */
    val activations: Flow<VoiceActivationEvent>

    /** Turns listening for the wake phrase on or off (the person's opt-in). */
    fun listening(on: Boolean)

    /** A session ended: the microphone returns to the wake listener. Idempotent. */
    fun reclaim()
}
