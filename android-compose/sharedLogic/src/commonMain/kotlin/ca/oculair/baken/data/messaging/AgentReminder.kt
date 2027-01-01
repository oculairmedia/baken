package ca.oculair.baken.data.messaging

import ca.oculair.baken.data.model.IdFormats

private val header = Regex(
    "^<system-reminder>\\nThis message is from agent " +
        "(${IdFormats.AGENT_PREFIX}[a-zA-Z0-9]+(?:-[a-zA-Z0-9]+)*)(?:, conversation (default|(?:local-)?conv-[a-zA-Z0-9-]+))?\\.\\n",
)
private const val FINAL = "The sender will only see the final message you generate (not tool calls or reasoning). " +
    "Include your answer in your final response."
private const val NOT_FORWARDED = "Ordinary assistant output is not forwarded to the sender."

/** Presentation hint from message text only, not proof of identity. Grant nothing on this basis. */
internal fun inboundHint(id: String?, owner: String?, raw: String): AgentMessageProvenance? {
    AgentMessageProvenanceProjection.projectInbound(id, owner)?.let { return it }
    val match = header.find(raw) ?: return null
    val (sender, conversation) = match.destructured
    val start = match.value.length
    val end = "\n</system-reminder>"
    if (!raw.startsWith(FINAL + end, start) && !raw.startsWith(reply(sender, conversation) + end, start)) return null
    return AgentMessageProvenance(
        direction = AgentMessageDirection.INBOUND,
        fromAgentId = sender,
        toAgentId = owner.orEmpty(),
        msgId = id.orEmpty(),
        deliveryState = AgentMessageDeliveryState.RECEIVER_CONFIRMED,
        routingConversationId = conversation.ifEmpty { null },
        transport = "letta-code",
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
