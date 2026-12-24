package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.chat.stop.RunningReplyStop
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.ConversationRouteKey
import ca.oculair.baken.data.transport.api.AttachedFeeds
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** A conversation's Stop survives page rebinding and retires with the session scope. */
class ConversationStop internal constructor(
    /** Conversation owning the observed Stop. */
    val conversation: ConversationId,
    private val controller: StopController,
) {
    /** The control for this conversation, including the exact press callback. */
    val button: StateFlow<ChatStop> = controller.chatStop()

    /** Runs a local queue hold before pressing the same exact Stop button. */
    fun buttonWithQueueHold(hold: suspend (ConversationId) -> suspend (Boolean) -> Unit): StateFlow<ChatStop> =
        controller.chatStop(hold)

    /** Stops the currently observed reply without placing a plain Stop queue hold. */
    suspend fun stopRunning(): RunningReplyStop = controller.stopRunning()

    /** Each refusal is delivered to just one observer. */
    val refusals: Flow<Unit> = controller.notices.map { Unit }
}

/** Owns one Stop per agent and conversation for this transport generation. */
class SessionChatStops(private val transport: IChannelTransport, private val scope: CoroutineScope) {
    private val owners = mutableMapOf<ConversationRouteKey, ConversationStop>()

    /** Reopening the page does not restart observation or forget a pending press. */
    fun owner(agent: AgentId, conversation: ConversationId): ConversationStop = synchronized(owners) {
        val route = agent to conversation
        owners.getOrPut(route) { ConversationStop(conversation, StopController(scope, available(route))) }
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
