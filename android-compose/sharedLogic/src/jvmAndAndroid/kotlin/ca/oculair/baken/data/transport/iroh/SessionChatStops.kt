package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.ConversationRouteKey
import ca.oculair.baken.data.transport.api.AttachedFeeds
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.stop.ChannelStopEndpoint
import ca.oculair.baken.data.transport.appserver.stop.StopAvailability
import ca.oculair.baken.data.transport.appserver.stop.StopController
import ca.oculair.baken.data.transport.appserver.stop.StopFeed
import ca.oculair.baken.data.transport.appserver.stop.chatStop
import ca.oculair.baken.data.transport.appserver.stop.stopAvailability
import ca.oculair.baken.ui.chat.session.stop.ChatStop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** A conversation's Stop survives page rebinding and retires with the session scope. */
class ConversationStop internal constructor(controller: StopController, scope: CoroutineScope) {
    /** The control for this conversation, including the exact press callback. */
    val button: StateFlow<ChatStop> = controller.chatStop(scope)

    /** Each refusal is delivered to just one observer. */
    val refusals: Flow<Unit> = controller.notices.map { Unit }
}

/** Owns one Stop per agent and conversation for this transport generation. */
class SessionChatStops(private val transport: IChannelTransport, private val scope: CoroutineScope) {
    private val owners = mutableMapOf<ConversationRouteKey, ConversationStop>()

    /** Reopening the page does not restart observation or forget a pending press. */
    fun owner(agent: AgentId, conversation: ConversationId): ConversationStop = synchronized(owners) {
        val route = agent to conversation
        owners.getOrPut(route) { ConversationStop(StopController(scope, available(route)), scope) }
    }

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
