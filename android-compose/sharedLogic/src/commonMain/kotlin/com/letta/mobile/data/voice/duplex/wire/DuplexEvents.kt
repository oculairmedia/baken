package com.letta.mobile.data.voice.duplex.wire

import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.jvm.JvmInline

/** The playback epoch the server announces once per call; every acknowledgment carries it. */
@JvmInline
value class PlaybackEpoch(
    /** The epoch number. */
    val value: Long,
)

/** A server turn number (the helper request id that flushes and delegations name). */
@JvmInline
value class DuplexTurn(
    /** The turn number. */
    val value: Long,
)

/** The id of one delegated question. */
@JvmInline
value class DelegationId(
    /** The id as the server sent it. */
    val value: String,
)

/** What a delegated question asks for. */
enum class DelegationKind {
    /** Outside facts. */
    LOOKUP,

    /** Something to do. */
    ACTION,
}

/** What a helper event reports about a lookup; only [PLAYED] means the person heard it. */
enum class HelperStage(
    /** The wire name. */
    val wire: String,
) {
    /** Looking it up. */
    CHECKING("checking"),

    /** The answer is ready. */
    READY("ready"),

    /** Queued for the model to say. */
    SPOKEN("spoken"),

    /** Confirmed heard by acknowledgments. */
    PLAYED("played"),

    /** Paused under the person's speech. */
    PAUSED("paused"),

    /** Resumed after a backchannel. */
    RESUMED("resumed"),

    /** The person interrupted it. */
    INTERRUPTED("interrupted"),

    /** Dropped unspoken. */
    DROPPED("dropped"),

    /** Cancelled. */
    CANCELLED("cancelled"),

    /** The lookup failed. */
    FAILED("failed"),

    /** No evidence: Alba says she could not confirm it. */
    REFUSED("refused"),
    ;

    /** Whether this stage supersedes the turn, so a delegation for it must not be answered. */
    val supersedes: Boolean get() = this == INTERRUPTED || this == DROPPED || this == CANCELLED

    /** Wire lookup. */
    companion object {
        /** The stage named [wire], or null. */
        fun of(wire: String?): HelperStage? = entries.firstOrNull { it.wire == wire }
    }
}

/** A `0x07` event. Its [toString] never prints the words of a question or answer. */
sealed interface DuplexEvent {
    /** The call's playback epoch and frame length, once after the handshake. */
    data class Playback(
        /** The epoch acknowledgments must carry. */
        val epoch: PlaybackEpoch,
        /** Seconds per server audio frame. */
        val frameSeconds: Double,
    ) : DuplexEvent

    /** Discard unplayed audio in the stream range `[fromSeconds, toSeconds)` at once. */
    data class Flush(
        /** The epoch it belongs to. */
        val epoch: PlaybackEpoch,
        /** The interrupted turn. */
        val turn: DuplexTurn?,
        /** Range start, stream seconds. */
        val fromSeconds: Double,
        /** Range end (exclusive), stream seconds. */
        val toSeconds: Double,
    ) : DuplexEvent

    /** Lookup progress, for the voice card. */
    data class Helper(
        /** The request id (also the turn flushes name). */
        val turn: DuplexTurn?,
        /** What happened. */
        val stage: HelperStage,
    ) : DuplexEvent

    /** The server asks the client to answer [question] through the conversation's agent. */
    class Delegate(
        /** The delegation id. */
        val id: DelegationId,
        /** The turn it belongs to. */
        val turn: DuplexTurn,
        /** Lookup or action. */
        val kind: DelegationKind,
        /** The person's question; never log it. */
        val question: String,
    ) : DuplexEvent {
        override fun toString(): String = "Delegate(id=${id.value}, turn=${turn.value}, kind=$kind)"
    }

    /** Any other or malformed event (segment summaries, future types); ignored. */
    data class Other(
        /** The event's `type`, when it had one. */
        val type: String?,
    ) : DuplexEvent
}

/** Decodes one `0x07` payload; anything unreadable is [DuplexEvent.Other]. */
fun parseDuplexEvent(text: String): DuplexEvent {
    val obj = runCatching { LettaJson.wire.parseToJsonElement(text) as? JsonObject }.getOrNull()
        ?: return DuplexEvent.Other(null)
    val type = obj.string("type")
    return when (type) {
        "playback" -> playback(obj)
        "flush" -> flush(obj)
        "helper" -> helper(obj)
        "delegate" -> delegate(obj)
        else -> null
    } ?: DuplexEvent.Other(type)
}

private fun playback(obj: JsonObject): DuplexEvent? {
    val epoch = obj.long("epoch") ?: return null
    return DuplexEvent.Playback(PlaybackEpoch(epoch), obj.double("frame_s") ?: DEFAULT_FRAME_SECONDS)
}

private fun flush(obj: JsonObject): DuplexEvent? {
    val epoch = obj.long("epoch") ?: return null
    val from = obj.double("from") ?: return null
    val to = obj.double("to") ?: return null
    return DuplexEvent.Flush(PlaybackEpoch(epoch), obj.long("turn")?.let(::DuplexTurn), from, to)
}

private fun helper(obj: JsonObject): DuplexEvent? {
    val stage = HelperStage.of(obj.string("what")) ?: return null
    return DuplexEvent.Helper(obj.long("id")?.let(::DuplexTurn), stage)
}

private fun delegate(obj: JsonObject): DuplexEvent? {
    val id = obj.string("id") ?: obj.long("id")?.toString() ?: return null
    val turn = obj.long("turn") ?: return null
    val question = obj.string("question") ?: return null
    val kind = if (obj.string("kind") == "action") DelegationKind.ACTION else DelegationKind.LOOKUP
    return DuplexEvent.Delegate(DelegationId(id), DuplexTurn(turn), kind, question)
}

private fun JsonObject.primitive(key: String): JsonPrimitive? = this[key] as? JsonPrimitive

private fun JsonObject.string(key: String): String? = primitive(key)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.long(key: String): Long? = primitive(key)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

private fun JsonObject.double(key: String): Double? = primitive(key)?.takeUnless { it.isString }?.doubleOrNull

private const val DEFAULT_FRAME_SECONDS = 0.08
