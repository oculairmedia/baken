package com.letta.mobile.data.voice.alba.frame

import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.HelperRequestId
import com.letta.mobile.data.voice.alba.wire.PlaybackEpoch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** What a helper request (a lookup or an action) reports. An open set: unknown values read [UNKNOWN]. */
enum class HelperWhat(
    /** The name on the wire. */
    val wire: String,
) {
    /** The server is looking it up or acting on it. */
    CHECKING("checking"),

    /** The answer is ready. */
    READY("ready"),

    /** The answer was handed to the model to say. */
    SPOKEN("spoken"),

    /** The user heard the answer; the only value that means so. */
    PLAYED("played"),

    /** The answer was paused because the user started to talk. */
    PAUSED("paused"),

    /** The answer resumed after a backchannel. */
    RESUMED("resumed"),

    /** The user interrupted the answer. */
    INTERRUPTED("interrupted"),

    /** A stale answer was dropped unspoken. */
    DROPPED("dropped"),

    /** The request was cancelled. */
    CANCELLED("cancelled"),

    /** The request failed. */
    FAILED("failed"),

    /** No evidence was found: the model says it could not confirm. */
    REFUSED("refused"),

    /** A quick action ran. */
    ACTION("action"),

    /** The guardrail corrected the model's own speech. */
    GUARD("guard"),

    /** A value this client does not know. */
    UNKNOWN(""),
    ;

    /** Shared lookups. */
    companion object {
        /** The value for a wire name; [UNKNOWN] for anything else. */
        fun fromWire(name: String?): HelperWhat = entries.firstOrNull { it != UNKNOWN && it.wire == name } ?: UNKNOWN
    }
}

/** What a helper request is. */
enum class HelperKind {
    /** A question needing outside facts. */
    LOOKUP,

    /** A device action such as a timer. */
    ACTION,

    /** A value this client does not know. */
    UNKNOWN,
}

/** A `0x07` event of the duplex call. */
sealed interface AlbaEvent

/** `playback`: the epoch every ack carries, announced once after the handshake. */
@Serializable
data class PlaybackEvent(
    /** The epoch to acknowledge. */
    val epoch: PlaybackEpoch,
    /** Seconds per audio frame (0.08). */
    @SerialName("frame_s") val frameSeconds: Double? = null,
) : AlbaEvent

/** `flush`: discard buffered audio in stream seconds `[from, to)`. */
@Serializable
data class FlushEvent(
    /** The epoch the range belongs to; a flush for another epoch is stale. */
    val epoch: PlaybackEpoch,
    /** The helper turn, or -1 for the guardrail. */
    val turn: Int? = null,
    /** Start of the range, stream seconds (inclusive). */
    val from: Double,
    /** End of the range, stream seconds (exclusive). */
    val to: Double,
) : AlbaEvent

/** `helper`: progress of a lookup or action, for chips. [turn] and [answer] quote the user and the answer. */
@Serializable
data class HelperEvent(
    /** The request. */
    val id: HelperRequestId,
    /** The wire name of what happened; see [what]. */
    @SerialName("what") val whatWire: String,
    /** The wire name of the request kind; see [requestKind]. */
    val kind: String? = null,
    /** The user's request (the server keeps 120 characters). */
    val turn: AlbaText? = null,
    /** The answer text, set only for ready, spoken and action. */
    val answer: AlbaText? = null,
    /** Extra detail such as played and total words. */
    val detail: JsonObject? = null,
) : AlbaEvent {
    /** What happened. */
    val what: HelperWhat get() = HelperWhat.fromWire(whatWire)

    /** What the request is. */
    val requestKind: HelperKind
        get() = when (kind) {
            "lookup" -> HelperKind.LOOKUP
            "action" -> HelperKind.ACTION
            else -> HelperKind.UNKNOWN
        }
}

/** `seed`: whether the server took the triage utterance as the call's first turn. */
@Serializable
data class SeedEvent(
    /** True when prefilled; false means the device replays its utterance. */
    val ok: Boolean,
    /** Frames prefilled. */
    val frames: Int? = null,
    /** KV frames added. */
    val kv: Int? = null,
    /** Encoding milliseconds. */
    @SerialName("encode_ms") val encodeMillis: Long? = null,
    /** Total milliseconds. */
    val ms: Long? = null,
    /** Why it failed. */
    val error: String? = null,
) : AlbaEvent

/** `segment`: a diagnostic ledger summary of one spoken segment; not shown to the user. */
@Serializable
data class SegmentEvent(
    /** The segment id. */
    val seg: String,
    /** The helper turn. */
    val turn: Int? = null,
    /** `answer`, `filler`, `action` or `note`. */
    val kind: String? = null,
    /** `queued`, `speaking`, `sent`, `played`, `interrupted` or `cancelled`. */
    val state: String? = null,
    /** Pieces of the segment. */
    val tokens: Int? = null,
    /** Pieces written so far. */
    val written: Int? = null,
    /** Pieces confirmed heard. */
    val played: Int? = null,
    /** Pieces whose audio was dropped. */
    val dropped: Int? = null,
    /** Words in the segment. */
    val words: Int? = null,
    /** Words heard. */
    @SerialName("played_words") val playedWords: Int? = null,
    /** The output frame range written. */
    val frames: List<Int>? = null,
    /** Why it was cancelled or interrupted. */
    val reason: String? = null,
) : AlbaEvent

/** `delegate` (delegate=client only): a turn the server hands to the app's own agent. */
@Serializable
data class DelegateEvent(
    /** The request id the answer must carry. */
    val id: HelperRequestId,
    /** The transcribed request; the answer repeats it exactly. */
    val turn: AlbaText,
    /** `lookup` or `action`; see [requestKind]. */
    val kind: String? = null,
    /** The transcribed request. */
    val question: AlbaText? = null,
) : AlbaEvent {
    /** What the request is. */
    val requestKind: HelperKind
        get() = when (kind) {
            "lookup" -> HelperKind.LOOKUP
            "action" -> HelperKind.ACTION
            else -> HelperKind.UNKNOWN
        }
}

/** An event whose `type` this client does not know; carried, never thrown. */
data class UnknownEvent(
    /** The event's `type`, empty when absent. */
    val type: String,
    /** The whole event. */
    val json: JsonObject,
) : AlbaEvent
