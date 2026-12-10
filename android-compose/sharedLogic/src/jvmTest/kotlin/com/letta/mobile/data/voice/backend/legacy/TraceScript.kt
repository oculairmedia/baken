package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.audio.opus.OggOpusWriter
import java.io.File
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The reference traces checked in under `docs/reference/contracts/fixtures/voice-live-reference/`. */
internal object ReferenceTraces {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, "docs/reference/contracts/fixtures/voice-live-reference/traces") }.first { it.isDirectory }

    /** Every trace directory name, sorted. */
    val names: List<String> = root.listFiles().orEmpty().filter { File(it, "trace.json").isFile }.map { it.name }.sorted()

    fun load(name: String): JsonObject = Json.parseToJsonElement(File(root, "$name/trace.json").readText()).jsonObject
}

/** How a scripted reply ended in the trace. */
private enum class ReplyEnd(val status: String) {
    SENT("completed"),
    CANCELLED("cancelled"),
    INTERRUPTED("incomplete"),
}

/** The response and item ids of one scripted reply. */
private class ReplyIds(val response: String, val item: String) {
    fun write(into: JsonObjectBuilder, type: FrameType) {
        into.put("type", type.wire); into.put("response_id", response); into.put("item_id", item)
    }
}

/** Who a scripted row belongs to. */
private enum class Speaker(val wire: String, val content: String) {
    USER("user", "input_audio"),
    ASSISTANT("assistant", "audio"),
}

/** The adapter frame types a script writes. */
private enum class FrameType(val wire: String) {
    SESSION_CREATED("session.created"),
    SPEECH_STARTED("input_audio_buffer.speech_started"),
    SPEECH_STOPPED("input_audio_buffer.speech_stopped"),
    COMMITTED("input_audio_buffer.committed"),
    USER_PARTIAL("conversation.item.input_audio_transcription.delta"),
    ITEM_CREATED("conversation.item.created"),
    ITEM_DONE("conversation.item.done"),
    ITEM_TRUNCATED("conversation.item.truncated"),
    RESPONSE_CREATED("response.created"),
    RESPONSE_DONE("response.done"),
    TEXT_DELTA("response.audio_transcript.delta"),
    TEXT_DONE("response.audio_transcript.done"),
    AUDIO_DELTA("response.audio.delta"),
    AUDIO_DONE("response.audio.done"),
    ENDED("voice.ended"),
}

/** A scripted frame: its [type] and the fields [body] writes. */
private fun frame(type: FrameType, body: JsonObjectBuilder.() -> Unit = {}): JsonObject =
    buildJsonObject { put("type", type.wire); body() }

/** One reply the adapter voices in a script: its words, its audio length in 80 ms frames and how it ended. */
private class ScriptedReply(val n: Int, val words: String, val frames: Int, val end: ReplyEnd) {
    val ids = ReplyIds("resp_$n", "item_a$n")
    val cut: Boolean get() = end != ReplyEnd.SENT
    val heard: String get() = words.take(words.length / 2)
}

/** A helper event of the trace: the helper id, what it did, its answer and when. */
private class HelperRow(val id: Long, val what: String, val answer: String, val at: Long) {
    val itemId: String get() = "helper_$id"
    val phase: String get() = HELPER_PHASES[what] ?: what
    val terminal: Boolean get() = phase in TERMINAL_PHASES
    val text: String? get() = answer.takeIf { it.isNotEmpty() && phase in ANSWER_PHASES }?.take(ANSWER_CHARS)

    companion object {
        val HELPER_PHASES = mapOf("superseded" to "dropped", "action" to "ready")
        val TERMINAL_PHASES = setOf("played", "interrupted", "dropped", "cancelled", "failed", "refused")
        val ANSWER_PHASES = setOf("ready", "spoken")
        const val ANSWER_CHARS = 300
    }
}

/** A user turn the script speaks: its item id, the words of it and the turn before. */
private class UserTurn(val item: String, val text: String?, val previous: String?)

/**
 * The frames the legacy adapter sends for a reference trace, in the adapter's own words (`/opt/voice-live/server.py`): the
 * trace fixes what happened (a spoken question or a seed, helper rows, each reply segment and how it ended, a barge-in) and this
 * writes it as Realtime frames with real Ogg pages (granules at 48 kHz) so reply sample counts can be checked. The audio is
 * synthetic: the replay proves framing and ordering, not codecs.
 */
internal class TraceScript(private val trace: JsonObject) {
    private val frames = mutableListOf<String>()
    private val words = trace.getValue("model_text_after_turn").jsonPrimitive.content.split(" ").filter { it.isNotEmpty() }
    private var wordAt = 0
    private val seeded = trace["opening_seed"].let { it != null && it !is JsonNull }
    private var users = 0
    private var lastUser: String? = null
    private val seenHelpers = mutableSetOf<String>()

    /** The frames, in order: the call opens, the user speaks (or the seed does), helpers and replies follow, the call ends. */
    fun frames(): List<String> {
        add(frame(FrameType.SESSION_CREATED) { put("session", session()) })
        if (!seeded) userTurn()
        (helpers().map { it.at to { helper(it) } } + replies()).sortedBy { it.first }.forEach { (_, write) -> write() }
        add(frame(FrameType.ENDED) { put("reason", "client_end") })
        return frames
    }

    private fun session() = buildJsonObject {
        put("call_id", "call-adapter")
        put("input_audio_format", "opus")
        put("output_audio_format", "opus")
        put("sample_rate_hz", SAMPLE_RATE)
        putJsonObject("turn_detection") { put("type", "server_vad") }
    }

    private fun question(): String? =
        trace.getValue("timeline").jsonObject.getValue("final_transcript").jsonObject["text"]?.jsonPrimitive?.contentOrNull

    private fun add(frame: JsonObject) {
        frames += frame.toString()
    }

    private fun userTurn() {
        val text = question()
        val turn = UserTurn("item_u${++users}", text, lastUser)
        add(frame(FrameType.SPEECH_STARTED) { put("item_id", turn.item); put("audio_start_sample", 0) })
        text?.split(" ")?.take(PARTIAL_WORDS)?.forEachIndexed { i, word ->
            add(
                frame(FrameType.USER_PARTIAL) {
                    put("item_id", turn.item); put("content_index", 0); put("delta", if (i == 0) word else " $word")
                },
            )
        }
        add(frame(FrameType.SPEECH_STOPPED) { put("item_id", turn.item); put("audio_end_sample", USER_SAMPLES) })
        add(frame(FrameType.COMMITTED) { put("item_id", turn.item); turn.previous?.let { put("previous_item_id", it) } })
        add(frame(FrameType.ITEM_CREATED) { put("item", message(turn.item, Speaker.USER, null)) })
        lastUser = turn.item
        add(frame(FrameType.ITEM_DONE) { put("item", message(turn.item, Speaker.USER, turn.text)) })
    }

    private fun helpers(): List<HelperRow> =
        trace.getValue("helper_events").jsonArray.map { it.jsonObject }.filter { it.str("what") != "guard" }
            .map { HelperRow(it.long("id"), it.str("what"), it.str("answer"), it.long("t")) }

    private fun helper(row: HelperRow) {
        val first = seenHelpers.add(row.itemId)
        val item = buildJsonObject {
            put("id", row.itemId); put("type", "function_call"); put("name", "lookup"); put("phase", row.phase)
            row.text?.let { put("text", it) }
        }
        val type = if (row.terminal && !first) FrameType.ITEM_DONE else FrameType.ITEM_CREATED
        add(frame(type) { put("item", item) })
    }

    private fun replies(): List<Pair<Long, () -> Unit>> {
        val segments = trace.getValue("reply_items").jsonObject.entries.filter { !it.key.startsWith("helper:") }
        if (segments.isEmpty()) return singleReply()
        return segments.mapIndexed { index, (_, value) ->
            val segment = value.jsonObject
            val reply = ScriptedReply(index + 1, take(segment.long("words").toInt()), segment.frames(), replyEnd(segment.str("state")))
            segment.long("first_t") to { voice(reply) }
        }
    }

    private fun JsonObject.frames(): Int = long("tokens").toInt().coerceAtLeast(1)

    /** A trace that logged no segments (a seeded call) still has the model's reply text: one completed reply. */
    private fun singleReply(): List<Pair<Long, () -> Unit>> {
        if (words.isEmpty()) return emptyList()
        val reply = ScriptedReply(1, take(words.size), words.size.coerceAtLeast(1), ReplyEnd.SENT)
        return listOf(0L to { voice(reply) })
    }

    private fun take(count: Int): String =
        words.drop(wordAt).take(count).also { wordAt += count }.joinToString(" ")

    /** The reply's words and audio; returns how many samples it voiced. */
    private fun speak(reply: ScriptedReply): Int {
        val writer = OggOpusWriter(serial = reply.n)
        var offset = 0
        var granule = 0L
        val chunks = if (reply.cut) reply.frames / 2 + 1 else reply.frames
        reply.words.split(" ").filter { it.isNotEmpty() }.forEachIndexed { i, word ->
            add(frame(FrameType.TEXT_DELTA) { reply.ids.write(this, FrameType.TEXT_DELTA); put("delta", if (i == 0) word else " $word") })
        }
        repeat(chunks) {
            granule += FRAME_GRANULES
            val page = writer.page(ByteArray(PACKET) { it.toByte() }, granule)
            add(frame(FrameType.AUDIO_DELTA) {
                reply.ids.write(this, FrameType.AUDIO_DELTA); put("content_index", 0)
                put("sample_offset", offset); put("delta", Base64.encode(page))
            })
            offset += FRAME_SAMPLES
        }
        return offset
    }

    private fun interrupt() {
        val item = "item_u${++users}"
        add(frame(FrameType.SPEECH_STARTED) { put("item_id", item); put("audio_start_sample", BARGE_SAMPLE) })
    }

    private fun voice(reply: ScriptedReply) {
        val ids = reply.ids
        add(frame(FrameType.RESPONSE_CREATED) { putJsonObject("response") { put("id", ids.response); put("status", "in_progress") } })
        add(frame(FrameType.ITEM_CREATED) { put("item", message(ids.item, Speaker.ASSISTANT, null)) })
        val offset = speak(reply)
        if (reply.cut) interrupt()
        add(frame(FrameType.AUDIO_DONE) { ids.write(this, FrameType.AUDIO_DONE); put("content_index", 0); put("audio_samples", offset) })
        add(frame(FrameType.TEXT_DONE) { ids.write(this, FrameType.TEXT_DONE); put("transcript", reply.words) })
        if (!reply.cut) add(frame(FrameType.ITEM_DONE) { put("item", message(ids.item, Speaker.ASSISTANT, reply.words)) })
        add(frame(FrameType.RESPONSE_DONE) { putJsonObject("response") { put("id", ids.response); put("status", reply.end.status) } })
        if (reply.cut) truncate(reply, offset)
    }

    private fun truncate(reply: ScriptedReply, offset: Int) {
        add(
            frame(FrameType.ITEM_TRUNCATED) {
                put("item_id", reply.ids.item); put("content_index", 0); put("audio_end_sample", offset / 2)
            },
        )
        add(frame(FrameType.ITEM_DONE) { put("item", message(reply.ids.item, Speaker.ASSISTANT, reply.heard)) })
    }

    private fun message(id: String, speaker: Speaker, transcript: String?) = buildJsonObject {
        put("id", id); put("type", "message"); put("role", speaker.wire)
        putJsonArray("content") {
            add(buildJsonObject { put("type", speaker.content); transcript?.let { put("transcript", it) } })
        }
        transcript?.let { put("transcript", it) }
    }

    private fun replyEnd(state: String): ReplyEnd = when (state) {
        "sent" -> ReplyEnd.SENT
        "cancelled" -> ReplyEnd.CANCELLED
        else -> ReplyEnd.INTERRUPTED
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.contentOrNull?.toDouble()?.toLong() ?: 0L

    private companion object {
        const val FRAME_SAMPLES = 1_920
        const val FRAME_GRANULES = 3_840L
        const val PACKET = 40
        const val SAMPLE_RATE = 24_000
        const val USER_SAMPLES = 48_000
        const val BARGE_SAMPLE = 96_000
        const val PARTIAL_WORDS = 3
    }
}
