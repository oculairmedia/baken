package com.letta.mobile.data.voice.alba.handsfree

import com.letta.mobile.data.voice.alba.handsfree.effect.ChimeTone
import com.letta.mobile.data.voice.alba.live.AlbaCallConnector
import com.letta.mobile.data.voice.alba.live.AlbaDownlinkDecoder
import com.letta.mobile.data.voice.alba.live.AlbaUplinkEncoder
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.QuickAction
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.engine.VoiceResponder
import com.letta.mobile.data.voice.wake.WakeWordSession

/**
 * The sound pieces hands-free mode runs on, all through the voice module's existing ports:
 * [microphone] (16 kHz frames, collected for as long as hands-free is armed), [openWake] (opens the
 * wake session for the chosen phrase, null when no engine can run) and [player] (direct answers and the call's
 * voice).
 */
class HandsFreeAudio(
    /** The microphone as fixed-size frames; the wake engine's format decides the rate. */
    val microphone: AudioFrameSource,
    /** Opens the wake-word session; null when no engine can run. The driver closes it. */
    val openWake: suspend (AlbaWakePhrase) -> WakeWordSession?,
    /** The speaker. */
    val player: AudioPlayer,
)

/**
 * The call's platform pieces: its WebSocket and the Opus codec halves (one decoder and one encoder
 * per call; the Android codec stage provides them).
 */
class CallPorts(
    /** Opens the call's socket. */
    val connector: AlbaCallConnector,
    /** A fresh downlink decoder for one call. */
    val newDecoder: () -> AlbaDownlinkDecoder,
    /** A fresh uplink encoder for one call. */
    val newEncoder: () -> AlbaUplinkEncoder,
)

/**
 * Runs the quick actions a triage decision hands to the device (timers, alarms, reminders, status),
 * natively so they fire in the background (requirements R23 and R24).
 */
fun interface AlbaQuickActions {
    /**
     * Applies [action] and returns the sentence to speak in place of the sidecar's confirmation, or null
     * to speak the sidecar's own (for example a timer that was just set).
     */
    suspend fun apply(action: QuickAction): String?

    /** Shared values. */
    companion object {
        /** Applies nothing; the sidecar's confirmation is spoken. */
        val None: AlbaQuickActions = AlbaQuickActions { null }
    }
}

/** Supplies the persona text for each call, at most about 1,600 characters (the server pins the system prompt). */
fun interface AlbaPersona {
    /** The persona for the next call; never blank. */
    fun text(): AlbaText

    /** Shared values. */
    companion object {
        /** The prototype's persona. */
        val Default: AlbaPersona = AlbaPersona {
            AlbaText(
                "You are Alba, a warm, easygoing AI companion. Speak naturally and briefly. Answer what you know, " +
                    "and ask for help when you need outside information. After relaying an answer, give the user room to respond.",
            )
        }
    }
}

/** Who answers the server's delegated turns, when delegation is on (`delegate=client`). */
class AlbaDelegation(
    /** The app's own responder, the same one the cascade voice mode uses. */
    val responder: VoiceResponder,
)

/** Plays the short tones. The driver calls it only when the chime setting is on. */
fun interface AlbaChime {
    /** Plays [tone]; returns when it has started (it need not wait for the sound to finish). */
    suspend fun play(tone: ChimeTone)

    /** Shared values. */
    companion object {
        /** Silent. */
        val None: AlbaChime = AlbaChime { }
    }
}
