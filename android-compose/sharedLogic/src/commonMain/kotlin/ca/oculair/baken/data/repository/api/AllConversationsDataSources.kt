package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation

/**
 * Remote HTTP conversation list surface for [ca.oculair.baken.data.repository.CachedAllConversationsRepository].
 */
interface ConversationRemoteSource {
    suspend fun listConversations(
        agentId: AgentId?,
        limit: Int?,
        after: String?,
        archiveStatus: String?,
        summarySearch: String?,
        order: String?,
        orderBy: String?,
    ): List<Conversation>
}

/**
 * Optional durable all-conversations cache (Room on Android). Domain [Conversation] values —
 * platforms own entity mapping.
 */
interface AllConversationsLocalCache {
    suspend fun getAllOnce(): List<Conversation>

    suspend fun upsert(conversation: Conversation)

    suspend fun upsertAll(conversations: List<Conversation>)

    suspend fun delete(conversationId: String)

    suspend fun deleteAll()

    suspend fun deleteAllRefreshStates()
}
