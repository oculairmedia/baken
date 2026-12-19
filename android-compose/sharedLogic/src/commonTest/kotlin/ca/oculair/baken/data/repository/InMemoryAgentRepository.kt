package ca.oculair.baken.data.repository

import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.api.IAgentRepository

/** In-memory test repositories hold full agents; there is no separate remote/list projection. */
internal abstract class InMemoryAgentRepository : IAgentRepository {
    override suspend fun getFreshAgent(id: AgentId, force: Boolean): Agent =
        getCachedAgent(id) ?: error("No agent ${id.value}")
}
