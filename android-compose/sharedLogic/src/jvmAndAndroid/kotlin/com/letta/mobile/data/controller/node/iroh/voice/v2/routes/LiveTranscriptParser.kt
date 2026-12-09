package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.model.MessageId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val idPattern = Regex("[A-Za-z0-9_-]{1,128}")

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal enum class TranscriptPart { User, Assistant, Compaction, Other }

/** Unsupported rows are ignored. A malformed user or assistant row invalidates the handoff. */
internal fun parseTranscript(snapshot: JsonArray): LiveTranscript? {
    var compaction: String? = null
    val spans = mutableListOf<TranscriptSpan>()
    for (row in snapshot.asReversed().filterIsInstance<JsonObject>()) {
        val part = transcriptPart(row)
        if (part == TranscriptPart.Other) continue
        if (part == TranscriptPart.Compaction) {
            compaction = compaction ?: row.string("summary")?.takeIf { it.isNotBlank() }
            continue
        }
        val message = row.string("id")?.takeIf(idPattern::matches) ?: return null
        spanOf(row, part, message)?.let(spans::add)
    }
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
