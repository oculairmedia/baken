package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.audio.AudioClip

/**
 * The audio of a finished turn, for the one case the host asks for it ([com.letta.mobile.data.voice.host.client.TriageReply.AudioRequested]).
 * Words go to the host first and audio never leaves the device unless the host asks; an ear that owns
 * no capture (the device's own recogniser) has none to give, and the host then decides from the
 * words alone.
 */
fun interface TurnAudio {
    /** The clip of [utterance]'s turn, or null when this device kept none. */
    suspend fun clipOf(utterance: VoiceUtterance): AudioClip?

    /** Shared sources. */
    companion object {
        /** No audio is kept: the host always decides from words. */
        val None: TurnAudio = TurnAudio { null }
    }
}
