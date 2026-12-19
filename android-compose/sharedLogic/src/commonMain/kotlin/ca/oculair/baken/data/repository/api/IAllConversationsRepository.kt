package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationCountEstimate
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.flow.StateFlow

interface IAllConversationsRepository {
    val conversations: StateFlow<List<Conversation>>
    val hasMore: StateFlow<Boolean>

    suspend fun loadNextPage()
    suspend fun refresh()
    fun hasFreshConversations(maxAgeMs: Long): Boolean
    suspend fun refreshIfStale(maxAgeMs: Long): Boolean
    fun handleOptimisticUpdate(conversation: Conversation)
    fun handleOptimisticDelete(conversationId: ConversationId)
    fun loadedCountEstimate(): ConversationCountEstimate?
}
