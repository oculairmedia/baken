package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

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
    val spans = speech.zip(ids).mapNotNull { (row, id) -> spanOf(row.first, row.second, id) }
    return LiveTranscript(spans, compaction)
}

private fun spanOf(row: JsonObject, part: TranscriptPart, message: String): TranscriptSpan? {
    val role = if (part == TranscriptPart.User) TranscriptRole.User else TranscriptRole.Assistant
    return transcriptText(row)?.takeIf { it.isNotBlank() }?.let { TranscriptSpan(role, MessageId(message), it) }
}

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
