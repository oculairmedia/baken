package ca.oculair.baken.data.messaging

import ca.oculair.baken.data.model.IdFormats

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val QUEUED = "<system-reminder>baken:queued-inputs</system-reminder>"

// mergeQueuedTurnInput emits a standalone newline part between inputs. Carry that bit
// through the string-only timeline, where the ordinary reminder scrub removes it.
internal fun queuedAgentText(parts: JsonElement?, text: String): String {
    if (parts !is JsonArray || parts.size < 3) return text
    val separator = (1 until parts.lastIndex).any { index ->
        val part = parts[index] as? JsonObject
        part?.get("type") == JsonPrimitive("text") && part?.get("text") == JsonPrimitive("\n")
    }
    return if (separator && inboundHint(null, null, text) != null) text + QUEUED else text
}

private val header = Regex(
    "<system-reminder>\\nThis message is from agent " +
        "(${IdFormats.AGENT_PREFIX}[a-zA-Z0-9]+(?:-[a-zA-Z0-9]+)*)(?:, conversation (default|(?:local-)?conv-[a-zA-Z0-9-]+))?\\.\\n",
)
private const val FINAL = "The sender will only see the final message you generate (not tool calls or reasoning). " +
    "Include your answer in your final response."
private const val NOT_FORWARDED = "Ordinary assistant output is not forwarded to the sender."

/** Presentation hint from message text only, not proof of identity. Grant nothing on this basis. */
internal fun inboundHint(id: String?, owner: String?, raw: String): AgentMessageProvenance? {
    AgentMessageProvenanceProjection.projectInbound(id, owner)?.let { return it }
    var offset = 0
    while (offset < raw.length) {
        val hint = parseAt(raw, offset, id, owner)
        if (hint != null) return hint
        offset = afterAutomaticBlock(raw, offset) ?: return null
    }
    return null
}

private fun afterAutomaticBlock(raw: String, offset: Int): Int? {
    val tag = when {
        raw.startsWith("<system-reminder>", offset) -> "system-reminder"
        raw.startsWith("<task-notification>", offset) -> "task-notification"
        else -> return null
    }
    val closing = "</$tag>"
    val end = raw.indexOf(closing, offset)
    if (end < 0) return null
    var next = end + closing.length
    while (next < raw.length && raw[next].isWhitespace()) next++
    return next
}

private fun parseAt(raw: String, offset: Int, id: String?, owner: String?): AgentMessageProvenance? {
    val match = header.matchAt(raw, offset) ?: return null
    val (sender, conversation) = match.destructured
    val start = offset + match.value.length
    val end = "\n</system-reminder>"
    if (!raw.startsWith(FINAL + end, start) && !raw.startsWith(reply(sender, conversation) + end, start)) return null
    return AgentMessageProvenance(
        direction = AgentMessageDirection.INBOUND,
        fromAgentId = sender,
        toAgentId = owner.orEmpty(),
        msgId = id.orEmpty(),
        deliveryState = AgentMessageDeliveryState.RECEIVER_CONFIRMED,
        routingConversationId = conversation.ifEmpty { null },
        transport = if (raw.endsWith(QUEUED)) "letta-code-queue" else "letta-code",
    )
}

private fun reply(sender: String, conversation: String): String {
    if (conversation.isEmpty()) return "$NOT_FORWARDED No return conversation was supplied."
    val default = conversation == IdFormats.DEFAULT_CONVERSATION_ID
    val tool = if (default) "agent_id $sender and " else ""
    val cli = if (default) "--agent $sender " else ""
    return "To reply, call SendAgentMessage with ${tool}conversation_id $conversation. " +
        "Only if that tool is unavailable, run letta -p ${cli}--conversation $conversation " +
        "--no-wait \"your reply\". $NOT_FORWARDED"
}
