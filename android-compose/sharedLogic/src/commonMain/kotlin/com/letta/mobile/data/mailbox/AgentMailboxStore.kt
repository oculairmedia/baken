package com.letta.mobile.data.mailbox

import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.AgentId
/** Host-owned mailbox query and mutation boundary. */
interface AgentMailboxStore {
    fun store(message: MailboxInboundMessage): Boolean
    /** Verify a persisted receipt without creating a record or notifying the recipient again. */
    fun matchesStored(message: MailboxInboundMessage): Boolean
    fun reply(message: MailboxInboundMessage, replyTo: String): Boolean
    fun list(agentId: AgentId, folder: String, beforeSeq: Long? = null, limit: Int = 100): List<MailItem>
    fun read(agentId: AgentId, msgId: MessageId, fromAgentId: AgentId): MailItem?
    fun claim(agentId: AgentId, msgId: MessageId, fromAgentId: AgentId, handlingConversationId: ConversationId): Boolean
    /** Returns the owning recipient for a stored message, without exposing its body or routing context. */
    fun recipientOf(msgId: MessageId, fromAgentId: AgentId): String?
}

/** Platform-neutral inbound payload used by the mailbox persistence boundary. */
data class MailboxInboundMessage(
    val msgId: String,
    val fromAgentId: String,
    val toAgentId: String,
    val body: String,
    val ts: Long,
    val replyTo: String? = null,
    val threadId: String? = null,
)
