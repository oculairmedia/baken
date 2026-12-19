package ca.oculair.baken.testutil

import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.AppServerRouteUnavailable
import ca.oculair.baken.data.repository.api.ConversationCrudRemoteSource
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation

fun armedConversationApi(): ConversationCrudRemoteSource = object : ConversationCrudRemoteSource {
    override suspend fun listConversations(
        agentId: AgentId?,
        limit: Int?,
        after: String?,
        archiveStatus: String?,
        summarySearch: String?,
        order: String?,
        orderBy: String?,
    ): List<Conversation> = throw AppServerRouteUnavailable(SessionRoute.CONVERSATIONS, "iroh://armed-http")
}
