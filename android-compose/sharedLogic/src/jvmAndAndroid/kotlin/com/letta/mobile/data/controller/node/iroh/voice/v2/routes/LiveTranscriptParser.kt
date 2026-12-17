package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallLine
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallNote
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallRecord
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceSpeaker
import com.letta.mobile.data.model.MessageId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val idPattern = Regex("[A-Za-z0-9_-]{1,128}")

/**
 * A chat row's id: the contract's id, or the App Server's id of one text part of a stored reply, `<row id>:assistant:<part>`
 * (a reply that followed its own reasoning or tool call is split into parts). Row ids never leave the host.
 */
private val rowIdPattern = Regex("[A-Za-z0-9_-]{1,128}(?::assistant:[0-9]{1,4})?")

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal enum class TranscriptPart { User, Assistant, Compaction, Other }

/** Unsupported rows are ignored. A malformed user or assistant row invalidates the handoff. */
internal fun parseTranscript(snapshot: JsonArray): LiveTranscript? {
    val rows = snapshot.asReversed().filterIsInstance<JsonObject>().map { it to transcriptPart(it) }
    // Rows are oldest first here, so the last non-blank summary is the newest, which stands in for everything before it.
    val compaction = rows.filter { it.second == TranscriptPart.Compaction }
        .mapNotNull { it.first.string("summary")?.takeIf(String::isNotBlank) }.lastOrNull()
    val speech = rows.filter { it.second == TranscriptPart.User || it.second == TranscriptPart.Assistant }
    val ids = speech.map { (row, _) -> row.string("id")?.takeIf(rowIdPattern::matches) ?: return null }
    val kept = speech.zip(ids).filterIndexed { index, _ -> !acknowledgesVoiceCall(speech, index) }
    return readSpeech(kept, compaction)
}

/**
 * The turns of a chat and the journaled voice calls ([VoiceCallRecord]) between them. A call is never a turn: it becomes a
 * [VoiceCallNote], told as history in the summary. Not the voice's own lines (the small voice model copies its recent lines, so
 * handing them back would let a bad habit reinforce itself call after call), and not the person's either: quoted as turns with
 * no answer after them, the newest would read as a live, unanswered request. The journal itself still records every line; only
 * the next call's context leaves them out.
 */
private fun readSpeech(rows: List<Pair<Pair<JsonObject, TranscriptPart>, String>>, compaction: String?): LiveTranscript {
    val spans = mutableListOf<TranscriptSpan>()
    val calls = mutableListOf<VoiceCallNote>()
    for ((row, id) in rows) {
        val text = transcriptText(row.first)?.takeIf { it.isNotBlank() } ?: continue
        val call = if (row.second == TranscriptPart.User) VoiceCallRecord.linesIn(text) else null
        if (call == null) spans += TranscriptSpan(roleOf(row.second), MessageId(id), text) else calls += noteOf(spans.size, call)
    }
    return LiveTranscript(spans, compaction, calls)
}

private fun noteOf(after: Int, lines: List<VoiceCallLine>) =
    VoiceCallNote(after, lines.filter { it.speaker == VoiceSpeaker.USER }.map { it.text })

private fun roleOf(part: TranscriptPart) = if (part == TranscriptPart.User) TranscriptRole.User else TranscriptRole.Assistant

/** The agent's bare acknowledgement of the journaled voice call just before it, which the call's instruction asked for. */
private fun acknowledgesVoiceCall(speech: List<Pair<JsonObject, TranscriptPart>>, index: Int): Boolean {
    val (row, part) = speech[index]
    if (part != TranscriptPart.Assistant || index == 0) return false
    val previous = speech[index - 1].takeIf { it.second == TranscriptPart.User }?.first ?: return false
    val isCall = transcriptText(previous)?.let(VoiceCallRecord::linesIn) != null
    return isCall && transcriptText(row)?.trim()?.trimEnd('.')?.equals(ACKNOWLEDGEMENT, ignoreCase = true) == true
}

private const val ACKNOWLEDGEMENT = "Noted"

private fun transcriptPart(row: JsonObject): TranscriptPart =
    when (row.string("message_type") ?: row.string("role")) {
        "user_message", "user" -> TranscriptPart.User
        "assistant_message", "assistant" -> TranscriptPart.Assistant
        "summary_message" -> TranscriptPart.Compaction
        else -> TranscriptPart.Other
    }

private val automaticContext = Regex("(?is)<(system-reminder|environment_context)>.*?(?:</\\1>|\\z)")

private fun transcriptText(row: JsonObject): String? {
    val text = row.string("content") ?: (row["content"] as? JsonArray)
        ?.mapNotNull(::textPart)?.joinToString("\n") ?: return null
    return automaticContext.replace(text, "").trim()
}

private fun textPart(part: JsonElement): String? =
    (part as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text")
