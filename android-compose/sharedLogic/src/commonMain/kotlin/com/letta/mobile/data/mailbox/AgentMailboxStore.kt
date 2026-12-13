package com.letta.mobile.data.mailbox

/** Host-owned mailbox query and mutation boundary. */
interface AgentMailboxStore {
    fun store(message: MailboxInboundMessage): Boolean
    /** Verify a persisted receipt without creating a record or notifying the recipient again. */
    fun matchesStored(message: MailboxInboundMessage): Boolean
    fun reply(message: MailboxInboundMessage, replyTo: String): Boolean
    fun list(agentId: String, folder: String, beforeSeq: Long? = null, limit: Int = 100): List<MailItem>
    fun read(agentId: String, msgId: String, fromAgentId: String): MailItem?
    fun claim(agentId: String, msgId: String, fromAgentId: String, handlingConversationId: String): Boolean
    /** Returns the owning recipient for a stored message, without exposing its body or routing context. */
    fun recipientOf(msgId: String, fromAgentId: String): String?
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
