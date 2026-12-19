package ca.oculair.baken.data.controller.extras.messaging

import ca.oculair.baken.data.mailbox.MailItem

internal data class SendRequest(
    val to: String,
    val body: String,
    val options: IrohMessageOptions,
)

internal data class ListRequest(
    val folder: String,
    val beforeSeq: Long?,
    val limit: Int,
)

internal data class MessageReference(
    val msgId: String,
    val fromAgentId: String,
)

internal data class ReplyRequest(
    val message: MessageReference,
    val body: String,
    val replyMsgId: String?,
) {
    fun toSendRequest(original: MailItem): SendRequest = SendRequest(
        to = original.fromAgentId,
        body = body,
        options = IrohMessageOptions(
            msgId = replyMsgId ?: "reply-${message.msgId}",
            replyTo = original.msgId,
            threadId = original.threadId,
        ),
    )
}

internal data class ClaimRequest(
    val message: MessageReference,
    val handlingConversationId: String,
)
