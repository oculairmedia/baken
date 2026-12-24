package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.transport.iroh.IrohChannelTransport

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.ConversationRouteKey
import ca.oculair.baken.data.transport.api.AttachedFeeds
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** Owns one Stop per agent and conversation for this transport generation. */
class SessionChatStops(private val transport: IChannelTransport, scope: CoroutineScope) {
    private val owners = ConversationStops(scope, ::available)

    /** Reopening the page does not restart observation or forget a pending press. */
    fun owner(agent: AgentId, conversation: ConversationId): ConversationStop = owners.owner(agent, conversation)

    private fun available(route: ConversationRouteKey): Flow<StopAvailability> {
        val feeds = transport.activeTurnEvents as? AttachedFeeds ?: return flowOf(StopAvailability.Idle)
        return feeds.stopAvailability(route) { channel ->
            val source = channel as? IrohChannelTransport
            val endpoint = ChannelStopEndpoint(channel) { agent, conversation ->
                checkNotNull(source).refreshDisplayedTurn(AppServerRuntimeScope(agent.value, conversation.value))
            }
            StopFeed(endpoint, source?.runningServerTurns ?: flowOf(emptyMap()))
        }
    }
}
