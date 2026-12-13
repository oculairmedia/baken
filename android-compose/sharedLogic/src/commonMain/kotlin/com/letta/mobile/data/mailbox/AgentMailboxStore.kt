package com.letta.mobile.data.mailbox

import kotlin.jvm.JvmInline

/** A sender or recipient within the durable mailbox, independent of the chat model. */
@JvmInline
value class MailboxParticipant(val value: String)

/** Sender-scoped idempotency key, also used for the root of a mailbox thread. */
@JvmInline
value class MailboxMessageId(val value: String)

/** Recipient-owned handling context, not a sender-selected destination. */
@JvmInline
value class MailboxContextId(val value: String)

/** Host-owned mailbox query and mutation boundary. */
interface AgentMailboxStore {
    fun store(message: MailboxInboundMessage): Boolean
    /** Verify a persisted receipt without creating a record or notifying the recipient again. */
    fun matchesStored(message: MailboxInboundMessage): Boolean
    fun reply(message: MailboxInboundMessage, replyTo: String): Boolean
    fun list(agentId: MailboxParticipant, folder: String, beforeSeq: Long? = null, limit: Int = 100): List<MailItem>
    fun read(agentId: MailboxParticipant, msgId: MailboxMessageId, fromAgentId: MailboxParticipant): MailItem?
    fun claim(
        agentId: MailboxParticipant,
        msgId: MailboxMessageId,
        fromAgentId: MailboxParticipant,
        handlingConversationId: MailboxContextId,
    ): Boolean
    /** Returns the owning recipient for a stored message, without exposing its body or routing context. */
    fun recipientOf(msgId: MailboxMessageId, fromAgentId: MailboxParticipant): String?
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
