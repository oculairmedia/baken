package ca.oculair.baken.data.repository

import ca.oculair.baken.data.repository.api.MessageIrohTimelineSource
import ca.oculair.baken.data.repository.api.MessageTimelinePage
import ca.oculair.baken.data.timeline.IrohAdminRpcTimelineTransport

/** Adapts [IrohAdminRpcTimelineTransport] to [MessageIrohTimelineSource] for [CachedMessageRepository]. */
class IrohAdminRpcMessageTimelineSource(
    private val transport: IrohAdminRpcTimelineTransport,
) : MessageIrohTimelineSource {
    override fun shouldUseIroh(): Boolean = transport.shouldUseIroh()

    override suspend fun listOlderConversationMessages(
        conversationId: String,
        beforeMessageId: String,
        limit: Int,
    ) = transport.listOlderConversationMessages(
        conversationId = conversationId,
        beforeMessageId = beforeMessageId,
        limit = limit,
    )

    override suspend fun listOlderConversationMessagesPage(
        conversationId: String,
        beforeMessageId: String,
        limit: Int,
    ): MessageTimelinePage {
        val page = transport.listOlderConversationMessagesPage(
            conversationId = conversationId,
            beforeMessageId = beforeMessageId,
            limit = limit,
        )
        return MessageTimelinePage(messages = page.messages, hasMore = page.hasMore)
    }
}
