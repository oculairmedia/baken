package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.audio.opus.OggOpusWriter
import java.io.File
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
private class ReplyIds(val response: String, val item: String)

/** Who a scripted row belongs to. */
private enum class Speaker(val wire: String, val content: String) {
    USER("user", "input_audio"),
    ASSISTANT("assistant", "audio"),
}

/** One reply the adapter voices in a script: its words, its audio length in 80 ms frames and how it ended. */
private class ScriptedReply(val n: Int, val words: String, val frames: Int, val end: ReplyEnd) {
    val ids = ReplyIds("resp_$n", "item_a$n")
    val cut: Boolean get() = end != ReplyEnd.SENT
}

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
    private val seeded = trace["opening_seed"].let { it != null && it !is kotlinx.serialization.json.JsonNull }
    private var user = 0
    private var lastUser: String? = null
    private val seenHelpers = mutableSetOf<String>()

    /** The frames, in order: the call opens, the user speaks (or the seed does), helpers and replies follow, the call ends. */
    fun frames(): List<String> {
        add(buildJsonObject {
            put("type", "session.created")
            putJsonObject("session") {
                put("call_id", "call-adapter")
                put("input_audio_format", "opus")
                put("output_audio_format", "opus")
                put("sample_rate_hz", 24_000)
                putJsonObject("turn_detection") { put("type", "server_vad") }
            }
        })
        if (!seeded) userTurn(question())
        val timed = helperEvents() + replies()
        timed.sortedBy { it.first }.forEach { (_, write) -> write() }
        add(buildJsonObject { put("type", "voice.ended"); put("reason", "client_end") })
        return frames
    }

    private fun question(): String? =
        trace.getValue("timeline").jsonObject.getValue("final_transcript").jsonObject["text"]?.jsonPrimitive?.contentOrNull

    private fun add(frame: JsonObject) {
        frames += frame.toString()
    }

    private fun userTurn(text: String?) {
        val item = "item_u${++user}"
        add(buildJsonObject { put("type", "input_audio_buffer.speech_started"); put("item_id", item); put("audio_start_sample", 0) })
        text?.split(" ")?.take(3)?.forEachIndexed { i, word ->
            add(buildJsonObject {
                put("type", "conversation.item.input_audio_transcription.delta"); put("item_id", item)
                put("content_index", 0); put("delta", if (i == 0) word else " $word")
            })
        }
        add(buildJsonObject { put("type", "input_audio_buffer.speech_stopped"); put("item_id", item); put("audio_end_sample", 48_000) })
        add(buildJsonObject {
            put("type", "input_audio_buffer.committed"); put("item_id", item); lastUser?.let { put("previous_item_id", it) }
        })
        add(buildJsonObject { put("type", "conversation.item.created"); put("item", message(item, Speaker.USER, null)) })
        lastUser = item
        add(buildJsonObject { put("type", "conversation.item.done"); put("item", message(item, Speaker.USER, text)) })
    }

    private fun helperEvents(): List<Pair<Long, () -> Unit>> =
        trace.getValue("helper_events").jsonArray.map { it.jsonObject }.filter { it.str("what") != "guard" }.map { event ->
            event.long("t") to { helper(event) }
        }

    private fun helper(event: JsonObject) {
        val phase = HELPER_PHASES[event.str("what")] ?: event.str("what")
        val id = "helper_${event.long("id")}"
        val first = seenHelpers.add(id)
        val terminal = phase in TERMINAL_PHASES
        val answer = event.str("answer").takeIf { it.isNotEmpty() && phase in ANSWER_PHASES }
        val item = buildJsonObject {
            put("id", id); put("type", "function_call"); put("name", "lookup"); put("phase", phase)
            answer?.let { put("text", it.take(300)) }
        }
        val type = if (terminal && !first) "conversation.item.done" else "conversation.item.created"
        add(buildJsonObject { put("type", type); put("item", item) })
    }

    private fun replies(): List<Pair<Long, () -> Unit>> {
        val segments = trace.getValue("reply_items").jsonObject.entries.filter { !it.key.startsWith("helper:") }
        if (segments.isEmpty()) return singleReply()
        return segments.mapIndexed { index, (_, value) ->
            val segment = value.jsonObject
            val frames = segment.long("tokens").toInt().coerceAtLeast(1)
            val reply = ScriptedReply(index + 1, take(segment.long("words").toInt()), frames, replyEnd(segment.str("state")))
            segment.long("first_t") to { voice(reply) }
        }
    }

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
            add(
                buildJsonObject {
                    reply.ids.put(this, "response.audio_transcript.delta")
                    put("delta", if (i == 0) word else " $word")
                },
            )
        }
        repeat(chunks) {
            granule += FRAME_GRANULES
            val page = writer.page(ByteArray(PACKET) { it.toByte() }, granule)
            add(delta(reply.ids, offset, page))
            offset += FRAME_SAMPLES
        }
        return offset
    }

    private fun interrupt() {
        val item = "item_u${++user}"
        add(buildJsonObject { put("type", "input_audio_buffer.speech_started"); put("item_id", item); put("audio_start_sample", 96_000) })
    }

    private fun voice(reply: ScriptedReply) {
        val ids = reply.ids
        add(
            buildJsonObject {
                put("type", "response.created")
                putJsonObject("response") { put("id", ids.response); put("status", "in_progress") }
            },
        )
        add(buildJsonObject { put("type", "conversation.item.created"); put("item", message(ids.item, Speaker.ASSISTANT, null)) })
        val offset = speak(reply)
        if (reply.cut) interrupt()
        add(buildJsonObject { ids.put(this, "response.audio.done"); put("content_index", 0); put("audio_samples", offset) })
        add(buildJsonObject { ids.put(this, "response.audio_transcript.done"); put("transcript", reply.words) })
        if (!reply.cut) add(done(message(ids.item, Speaker.ASSISTANT, reply.words)))
        add(
            buildJsonObject {
                put("type", "response.done")
                putJsonObject("response") { put("id", ids.response); put("status", reply.end.status) }
            },
        )
        if (reply.cut) truncate(reply, offset)
    }

    private fun truncate(reply: ScriptedReply, offset: Int) {
        add(
            buildJsonObject {
                put("type", "conversation.item.truncated"); put("item_id", reply.ids.item); put("content_index", 0)
                put("audio_end_sample", offset / 2)
            },
        )
        add(done(message(reply.ids.item, Speaker.ASSISTANT, reply.words.take(reply.words.length / 2))))
    }

    private fun done(item: JsonObject) = buildJsonObject { put("type", "conversation.item.done"); put("item", item) }

    private fun ReplyIds.put(into: JsonObjectBuilder, type: String) {
        into.put("type", type); into.put("response_id", response); into.put("item_id", item)
    }

    private fun delta(ids: ReplyIds, offset: Int, page: ByteArray) = buildJsonObject {
        ids.put(this, "response.audio.delta"); put("content_index", 0)
        put("sample_offset", offset); put("delta", Base64.encode(page))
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
        val HELPER_PHASES = mapOf("superseded" to "dropped", "action" to "ready")
        val TERMINAL_PHASES = setOf("played", "interrupted", "dropped", "cancelled", "failed", "refused")
        val ANSWER_PHASES = setOf("ready", "spoken")
        const val FRAME_SAMPLES = 1_920
        const val FRAME_GRANULES = 3_840L
        const val PACKET = 40
    }
}
