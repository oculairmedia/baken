package com.letta.mobile.data.voice.alba.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The answer of `POST /hf/partial`. */
@Serializable
data class PartialResponse(
    /** The chunk was accepted. */
    val ok: Boolean,
    /** Whether speculation is on for this request. */
    val spec: Boolean? = null,
)

/** The body of `POST /hf/tts`. */
@Serializable
data class TtsRequest(
    /** The line to speak (the server keeps the first 400 characters). */
    val text: String,
    /** The device, inside a turn. */
    val device: AlbaDeviceId? = null,
    /** The epoch, inside a turn; a request without one is not lease-guarded. */
    val epoch: LeaseEpoch? = null,
)

/** The answer of `POST /hf/live_turn`: how likely the utterance ends the conversation. */
@Serializable
data class LiveTurnResponse(
    /** The probability that the user is ending the conversation, 0..1. */
    val ending: Double,
    /** How many words the utterance had; zero means nothing was said. */
    val words: Int = 0,
    /** The utterance was a question. */
    val question: Boolean = false,
    /** Speech-to-text milliseconds. */
    @SerialName("stt_ms") val sttMillis: Long? = null,
    /** Decision milliseconds; absent when there were no words. */
    @SerialName("jev_ms") val decisionMillis: Long? = null,
)

/** What an auto-end report counts. */
enum class AutoEndKind(
    /** The name on the wire. */
    val wire: String,
) {
    /** The call was ended automatically. */
    ENDED("ended"),

    /** The user cancelled the automatic end. */
    CANCELLED("cancelled"),
}

/** The body of `POST /hf/auto_end`; counters only. */
@Serializable
data class AutoEndReport(
    /** The kind's wire name; see [AutoEndKind]. */
    val what: String,
    /** A short reason (the server keeps 40 characters). */
    val reason: String,
    /** Milliseconds from the goodbye (ended) or the grace window's start (cancelled). */
    val ms: Long,
)
