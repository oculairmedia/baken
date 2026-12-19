package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.LettaResponse
import ca.oculair.baken.data.model.MessageCreateRequest
import ca.oculair.baken.data.model.MessageSearchRequest
import ca.oculair.baken.data.model.MessageSearchResult

/**
 * Remote HTTP message admin surface used by [ca.oculair.baken.data.repository.CachedMessageRepository].
 * Platform modules supply Ktor/[MessageApi] bindings; Iroh older-page reads go through
 * [MessageIrohTimelineSource]; approvals may route through [ca.oculair.baken.data.repository.IrohAdminRpcApprovalSource].
 */
interface MessageRemoteSource {
    suspend fun fetchRecentMessages(
        conversationId: ConversationId,
        messageLimit: Int,
        beforeMessageId: String?,
    ): List<LettaMessage>

    suspend fun listMessages(
        agentId: AgentId,
        limit: Int?,
        before: String?,
        after: String?,
        order: String?,
        conversationId: ConversationId?,
    ): List<LettaMessage>

    suspend fun listConversationMessages(
        conversationId: ConversationId,
        limit: Int?,
        after: String?,
        order: String?,
    ): List<LettaMessage>

    suspend fun sendMessage(agentId: AgentId, request: MessageCreateRequest): LettaResponse

    suspend fun cancelMessage(agentId: AgentId, runIds: List<String>?): Map<String, String>

    suspend fun searchMessages(request: MessageSearchRequest): List<MessageSearchResult>

    suspend fun resetMessages(agentId: AgentId)
}

/**
 * Iroh admin_rpc older-history reads for [ca.oculair.baken.data.repository.CachedMessageRepository].
 * Implemented by [ca.oculair.baken.data.repository.IrohAdminRpcMessageTimelineSource] on Android.
 */
interface MessageIrohTimelineSource {
    fun shouldUseIroh(): Boolean

    suspend fun listOlderConversationMessages(
        conversationId: String,
        beforeMessageId: String,
        limit: Int,
    ): List<LettaMessage>

    suspend fun listOlderConversationMessagesPage(
        conversationId: String,
        beforeMessageId: String,
        limit: Int,
    ): MessageTimelinePage
}

/** Platform-neutral counterpart to the timeline transport's trimmed page wrapper. */
data class MessageTimelinePage(
    val messages: List<LettaMessage>,
    val hasMore: Boolean?,
)
