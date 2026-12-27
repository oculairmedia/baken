package ca.oculair.baken.data.session.graph

import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.UnservedStandIn
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.repository.api.IConversationRepository
import kotlinx.coroutines.flow.Flow

/**
 * The conversation repositories a host graph leaves unbound.
 *
 * a host that binds no conversation repository gets this stand-in, which
 * fails every call as the unserved [SessionRoute.CONVERSATIONS] route. The agent, admin, schedule and
 * step repositories need no equivalent here: an App Server repository with no client, or their
 * [ca.oculair.baken.data.backend.RemoteRoute.Absent] form, already answers that way.
 */
internal class UnservedConversationRepository :
    UnservedStandIn(SessionRoute.CONVERSATIONS, "IConversationRepository"),
    IConversationRepository {
    override fun getConversations(agentId: AgentId): Flow<List<Conversation>> = unserved("getConversations")
    override fun getCachedConversations(agentId: AgentId): List<Conversation> = unserved("getCachedConversations")
    override fun canCancelConversationRuns(): Boolean = unserved("canCancelConversationRuns")
    override fun canRecompileConversations(): Boolean = unserved("canRecompileConversations")
}
