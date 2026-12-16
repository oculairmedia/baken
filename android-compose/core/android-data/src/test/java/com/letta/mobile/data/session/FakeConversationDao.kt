package com.letta.mobile.data.session

import com.letta.mobile.data.local.ConversationDao
import com.letta.mobile.data.local.ConversationEntity
import com.letta.mobile.data.local.ConversationMeta
import com.letta.mobile.data.local.ConversationRefreshEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

internal class FakeConversationDao : ConversationDao {
    val conversations = MutableStateFlow<List<ConversationEntity>>(emptyList())
    val refreshStates = mutableMapOf<String, ConversationRefreshEntity>()

    override fun observeForAgent(agentId: String): Flow<List<ConversationEntity>> =
        conversations.map { rows -> rows.filter { it.agentId == agentId } }

    override fun observeForAgentMeta(agentId: String): Flow<List<ConversationMeta>> =
        conversations.map { rows ->
            rows.filter { it.agentId == agentId }.map(::toMeta)
        }

    override suspend fun getForAgentOnce(agentId: String): List<ConversationEntity> =
        conversations.value.filter { it.agentId == agentId }

    override suspend fun getForAgentOnceMeta(agentId: String): List<ConversationMeta> =
        conversations.value.filter { it.agentId == agentId }.map(::toMeta)

    override suspend fun getAllOnce(): List<ConversationEntity> = conversations.value

    override suspend fun getAllOnceMeta(): List<ConversationMeta> = conversations.value.map(::toMeta)

    override suspend fun summarySlice(id: String, start: Int): ByteArray? =
        conversations.value.firstOrNull { it.id == id }?.summary?.let { boundedSlice(it, start) }

    override suspend fun inContextMessageIdsSlice(id: String, start: Int): ByteArray? =
        conversations.value.firstOrNull { it.id == id }?.let { boundedSlice(it.inContextMessageIdsJson, start) }

    override suspend fun isolatedBlockIdsSlice(id: String, start: Int): ByteArray? =
        conversations.value.firstOrNull { it.id == id }?.let { boundedSlice(it.isolatedBlockIdsJson, start) }

    private fun boundedSlice(value: String, start: Int): ByteArray =
        value.toByteArray().copyOfRange(
            fromIndex = (start - 1).coerceAtMost(value.toByteArray().size),
            toIndex = (start - 1 + 262_144).coerceAtMost(value.toByteArray().size),
        )

    private fun toMeta(e: ConversationEntity) = ConversationMeta(
        id = e.id,
        agentId = e.agentId,
        createdAt = e.createdAt,
        updatedAt = e.updatedAt,
        lastMessageAt = e.lastMessageAt,
        archived = e.archived,
        archivedAt = e.archivedAt,
    )

    override suspend fun getByIdOnce(conversationId: String): ConversationEntity? =
        conversations.value.firstOrNull { it.id == conversationId }

    override suspend fun upsert(conversation: ConversationEntity) {
        conversations.value = conversations.value.filterNot { it.id == conversation.id } + conversation
    }

    override suspend fun upsertAll(conversations: List<ConversationEntity>) {
        conversations.forEach { upsert(it) }
    }

    override suspend fun delete(conversationId: String) {
        conversations.value = conversations.value.filterNot { it.id == conversationId }
    }

    override suspend fun deleteForAgent(agentId: String) {
        conversations.value = conversations.value.filterNot { it.agentId == agentId }
    }

    override suspend fun deleteForAgentExcept(agentId: String, keepIds: List<String>) {
        conversations.value = conversations.value.filterNot { it.agentId == agentId && it.id !in keepIds }
    }

    override suspend fun getRefreshState(agentId: String): ConversationRefreshEntity? = refreshStates[agentId]

    override suspend fun getAllRefreshStatesOnce(): List<ConversationRefreshEntity> = refreshStates.values.toList()

    override suspend fun upsertRefreshState(state: ConversationRefreshEntity) {
        refreshStates[state.agentId] = state
    }

    override suspend fun deleteAll() {
        conversations.value = emptyList()
    }

    override suspend fun deleteAllRefreshStates() {
        refreshStates.clear()
    }
}
