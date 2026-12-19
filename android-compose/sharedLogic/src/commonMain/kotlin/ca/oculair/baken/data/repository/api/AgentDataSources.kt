package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentCreateParams
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.AgentImportParams
import ca.oculair.baken.data.model.AgentSummary
import ca.oculair.baken.data.model.AgentUpdateParams
import ca.oculair.baken.data.model.ContextWindowOverview
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ImportedAgentsResponse

/**
 * Remote HTTP (or equivalent) agent admin surface used by [ca.oculair.baken.data.repository.CachedAgentRepository].
 * Platform modules supply Ktor/[AgentApi] bindings; Iroh traffic goes through [AgentIrohSource].
 */
interface AgentRemoteSource {
    suspend fun listAgents(limit: Int? = null, offset: Int? = null, tags: List<String>? = null): List<Agent>
    suspend fun listAgentsSlim(limit: Int? = null, offset: Int? = null, tags: List<String>? = null): List<AgentSummary>
    suspend fun getAgent(agentId: AgentId): Agent
    suspend fun getContextWindow(agentId: AgentId, conversationId: ConversationId? = null): ContextWindowOverview
    suspend fun countAgents(): Int
    suspend fun createAgent(params: AgentCreateParams): Agent
    suspend fun updateAgent(agentId: AgentId, params: AgentUpdateParams): Agent
    suspend fun deleteAgent(agentId: AgentId)
    suspend fun exportAgent(agentId: AgentId): String
    suspend fun importAgent(params: AgentImportParams): ImportedAgentsResponse
    suspend fun attachArchive(agentId: AgentId, archiveId: String)
    suspend fun detachArchive(agentId: AgentId, archiveId: String)
}

/**
 * Optional durable agent cache (Room on Android). Domain [Agent] values — platforms
 * own entity mapping.
 */
interface AgentLocalCache {
    suspend fun getAllOnce(): List<Agent>
    suspend fun insertAll(agents: List<Agent>)
    suspend fun upsert(agent: Agent)
    suspend fun deleteExcept(keepIds: List<String>)
    suspend fun deleteById(id: String)
    suspend fun deleteAll()
}

/**
 * Iroh admin_rpc agent surface. Implemented by [ca.oculair.baken.data.repository.IrohAdminRpcAgentSource]
 * (or Phase 4c sharedLogic equivalent).
 */
interface AgentIrohSource {
    fun shouldUseIroh(): Boolean
    suspend fun countAgents(): Int
    suspend fun listAgents(): List<Agent>
    suspend fun getAgent(id: AgentId): Agent
    suspend fun createAgent(paramsJson: String): Agent
    suspend fun updateAgent(id: AgentId, paramsJson: String): Agent
    suspend fun deleteAgent(id: AgentId)
    suspend fun getContextWindow(agentId: AgentId, conversationId: ConversationId?): ContextWindowOverview

    /** `agent.context` with the client's streamed total to match. */
    suspend fun getContextBreakdown(
        agentId: AgentId,
        conversationId: ConversationId?,
        reportedTotal: Int?,
    ): ContextWindowOverview = getContextWindow(agentId, conversationId)
}
