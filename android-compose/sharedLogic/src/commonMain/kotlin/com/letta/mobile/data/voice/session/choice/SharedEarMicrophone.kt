package com.letta.mobile.data.voice.session.choice

import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.loop.MicrophoneHandoff

/**
 * A microphone the wake-word listener and a session's ear share, as the engine factories see it: the
 * frames it produces, whether the next session's ear reads it ([earShares]) or opens a capture of its
 * own, and the ear's view of it ([earSource]), which starts at the wake hit so the words said right
 * after the phrase are heard. It is also the loop's [MicrophoneHandoff].
 */
interface SharedEarMicrophone : MicrophoneHandoff {
    /** The frames the microphone produces. */
    val format: AudioFrameFormat

    /**
     * Whether the ear of the session being built reads this microphone (a voice-activity ear), or opens a
     * capture of its own (the device's own recogniser). Set for each session before the loop activates:
     * a sharing ear is given the device without it ever closing, any other gets it released completely first.
     */
    fun earShares(shares: Boolean)

    /** The microphone for the session's ear: from the wake hit's position on when a hit started the session, else live. */
    fun earSource(): AudioFrameSource
}
