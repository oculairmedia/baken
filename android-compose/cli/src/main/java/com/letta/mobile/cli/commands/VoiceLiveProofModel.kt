package com.letta.mobile.cli.commands

import kotlinx.serialization.Serializable
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64

/**
 * One client-facing frame as the proof client saw it. It keeps the type, ids, sample counters and the audio bytes of a
 * reply delta, and never the transcript or any other text: the artifacts of a proof run carry types and timings only.
 */
internal class RecordedFrame(
    val atNs: Long,
    val type: String,
    val itemId: String? = null,
    val responseId: String? = null,
    val sampleOffset: Long? = null,
    val audio: ByteArray? = null,
    val audioSamples: Long? = null,
    val audioEndSample: Long? = null,
    val errorCode: String? = null,
    val reason: String? = null,
) {
    override fun toString(): String = "RecordedFrame(type=$type, item=$itemId)"
}

/** Turns the host's raw live frames into [RecordedFrame]s; a frame that is not a JSON object with a type is dropped. */
internal object ProofFrames {
    fun parse(raw: String, atNs: Long): RecordedFrame? {
        val obj = runCatching { LettaJson.wire.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val type = obj.str("type") ?: return null
        val response = obj["response"] as? JsonObject
        val item = obj["item"] as? JsonObject
        return RecordedFrame(
            atNs = atNs,
            type = type,
            itemId = obj.str("item_id") ?: item?.str("id"),
            responseId = obj.str("response_id") ?: response?.str("id"),
            sampleOffset = obj.num("sample_offset"),
            audio = if (type == DELTA) obj.str("delta")?.let { runCatching { Base64.decode(it) }.getOrNull() } else null,
            audioSamples = obj.num("audio_samples"),
            audioEndSample = obj.num("audio_end_sample"),
            errorCode = (obj["error"] as? JsonObject)?.str("code"),
            reason = obj.str("reason"),
        )
    }

    const val DELTA = "response.audio.delta"
    const val SESSION_CREATED = "session.created"
    const val SPEECH_STOPPED = "input_audio_buffer.speech_stopped"
    const val RESPONSE_CREATED = "response.created"
    const val RESPONSE_DONE = "response.done"
    const val AUDIO_DONE = "response.audio.done"
    const val TRUNCATED = "conversation.item.truncated"
    const val ENDED = "voice.ended"
    const val ERROR = "error"

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.num(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}

/** One `speech_stopped` the host sent and how long the host took to start answering it; null when no reply began before the call ended. */
@Serializable
internal data class StopStage(val item: String?, val speechStoppedToResponseCreatedMs: Long?)

/**
 * One reply the host began: how long its first audio took, and the audio's sample count as the host announced it against what
 * the Opus bytes decode to. A reply that was cut (truncated) announces what was delivered.
 */
@Serializable
internal data class ReplyStage(
    val response: String?,
    val item: String?,
    val responseCreatedToFirstDeltaMs: Long?,
    val announcedSamples: Long?,
    val decodedSamples: Long?,
    val deltas: Int,
)

/** What happened when the proof truncated a reply. */
@Serializable
internal data class TruncateRecord(
    val atSample: Long,
    val deltasBeforeTruncate: Int,
    val ackedAtSample: Long? = null,
    val deltasAfterSend: Int = 0,
    val deltasAfterAck: Int = 0,
    val responseDoneAfterMs: Long? = null,
)

/** The evidence that the agent's name reached the adapter, from the host's telemetry and the adapter's own log. */
@Serializable
internal data class ContextEvidence(
    val hostSentDigest: String? = null,
    val hostSentNamed: Boolean? = null,
    val adapterAppliedDigest: String? = null,
    val adapterAppliedNamed: Boolean? = null,
    val expectedDigest: String? = null,
)

/** One call, as written to the results file: every field is a type, an id, a count or a time. */
@Serializable
internal data class CallRecord(
    val build: String,
    val clip: String,
    val seq: Int,
    val valid: Boolean,
    val failures: List<String>,
    val callId: String? = null,
    val liveStartToSessionCreatedMs: Long? = null,
    val stops: List<StopStage> = emptyList(),
    val replies: List<ReplyStage> = emptyList(),
    val truncate: TruncateRecord? = null,
    val context: ContextEvidence? = null,
    val eventTypes: List<String> = emptyList(),
    val signature: List<String> = emptyList(),
    /** Every non-delta event as `type@ms-since-live.start[#item]`: types, ids and times only. */
    val timeline: List<String> = emptyList(),
    val callMs: Long = 0,
    val waitedForIdleMs: Long = 0,
)

/** The reply deltas of one answer, which interleave in a different order and count on every call. */
private val replyDeltas = setOf("response.audio.delta", "response.audio_transcript.delta", "response.text.delta")

/**
 * The call's event types in the order they first appeared: the skeleton two builds are compared on. It does not vary with how many
 * audio deltas a reply took.
 */
internal fun List<String>.firstSeenOrder(): List<String> = distinct()

/** The whole sequence with every run of reply deltas shown as one `reply-deltas` entry. */
internal fun List<String>.structure(): List<String> =
    map { if (it in replyDeltas) "reply-deltas" else it }.collapsed()

/** Collapses consecutive repeats: `[a, d, d, d, b]` becomes `[a, d×3, b]`, the shape two builds are compared on. */
internal fun List<String>.runLengths(): List<String> {
    val out = mutableListOf<String>()
    var i = 0
    while (i < size) {
        var j = i
        while (j < size && this[j] == this[i]) j++
        out += if (j - i == 1) this[i] else "${this[i]}×${j - i}"
        i = j
    }
    return out
}

/** The same list with the repeat counts dropped: the structural signature, which does not vary with reply length. */
internal fun List<String>.collapsed(): List<String> = fold(mutableListOf<String>()) { acc, t -> acc.also { if (it.lastOrNull() != t) it += t } }
