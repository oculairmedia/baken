package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.feed.channel.ConversationFeedRoute
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.RuntimeTurnEventSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** The session tap carries its scoped feed selection; turn observation stays on the original tap. */
internal class IrohAttachedFeeds(
    private val primary: IChannelTransport,
    events: RuntimeTurnEventSource,
) : RuntimeTurnEventSource by events, ConversationFeedRoute {
    private val routes = MutableStateFlow<Map<Pair<AgentId, ConversationId>, IChannelTransport>>(emptyMap())

    override fun feedTransport(agent: AgentId, conversation: ConversationId): Flow<IChannelTransport> =
        routes.map { it[agent to conversation] ?: primary }

    suspend fun whileAttached(
        agent: AgentId,
        conversation: ConversationId,
        attached: IChannelTransport,
        use: suspend () -> Unit,
    ) {
        val key = agent to conversation
        routes.update { it + (key to attached) }
        try {
            use()
        } finally {
            routes.update { if (it[key] === attached) it - key else it }
        }
    }
}

internal val IrohChannelTransport.attachedFeeds: IrohAttachedFeeds
    get() = activeTurnEvents as IrohAttachedFeeds
