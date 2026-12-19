package ca.oculair.baken.data.mailbox

import kotlinx.serialization.Serializable

/** A durable, public mailbox record. */
@Serializable
data class MailItem(
    val seq: Long,
    val msgId: String,
    val threadId: String,
    val fromAgentId: String,
    val toAgentId: String,
    val body: String,
    val ts: Long,
    val state: String,
    val originConversationId: String? = null,
    val handlingConversationId: String? = null,
    val replyTo: String? = null,
)
