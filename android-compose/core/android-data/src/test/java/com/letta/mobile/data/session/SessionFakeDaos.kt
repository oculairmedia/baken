package com.letta.mobile.data.session

import com.letta.mobile.data.local.AgentDao
import com.letta.mobile.data.local.AgentEntity
import com.letta.mobile.data.local.AgentMeta
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

internal class FakeAgentDao : AgentDao {
    private val agents = MutableStateFlow<List<AgentEntity>>(emptyList())

    override fun getAll(): Flow<List<AgentEntity>> = agents

    override fun getAllMeta(): Flow<List<AgentMeta>> = agents.map { rows ->
        rows.map(::toMeta)
    }

    override suspend fun getAllOnce(): List<AgentEntity> = agents.value

    override suspend fun getAllOnceMeta(): List<AgentMeta> = getAllMeta().first()

    override suspend fun descriptionSlice(id: String, start: Int): ByteArray? =
        agents.value.firstOrNull { it.id == id }?.let { boundedSlice(it.description, start) }

    override suspend fun tagsSlice(id: String, start: Int): ByteArray? =
        agents.value.firstOrNull { it.id == id }?.let { boundedSlice(it.tagsJson, start) }

    override suspend fun metadataSlice(id: String, start: Int): ByteArray? =
        agents.value.firstOrNull { it.id == id }?.let { boundedSlice(it.metadataJson, start) }

    override suspend fun insertAll(agents: List<AgentEntity>) {
        this.agents.value = agents
    }

    override suspend fun upsert(agent: AgentEntity) {
        agents.value = agents.value.filterNot { it.id == agent.id } + agent
    }

    override suspend fun deleteExcept(keepIds: List<String>) {
        agents.value = agents.value.filter { it.id in keepIds }
    }

    override suspend fun deleteById(id: String) {
        agents.value = agents.value.filterNot { it.id == id }
    }

    override suspend fun deleteAll() {
        agents.value = emptyList()
    }

    private fun boundedSlice(value: String?, start: Int): ByteArray? = value?.toByteArray()?.let { bytes ->
        bytes.copyOfRange(
            fromIndex = (start - 1).coerceAtMost(bytes.size),
            toIndex = (start - 1 + 262_144).coerceAtMost(bytes.size),
        )
    }

    private fun toMeta(e: AgentEntity) = AgentMeta(
        id = e.id,
        name = e.name,
        model = e.model,
        embedding = e.embedding,
        agentType = e.agentType,
        enableSleeptime = e.enableSleeptime,
        createdAt = e.createdAt,
        updatedAt = e.updatedAt,
        toolCount = e.toolCount,
        blockCount = e.blockCount,
    )
}
