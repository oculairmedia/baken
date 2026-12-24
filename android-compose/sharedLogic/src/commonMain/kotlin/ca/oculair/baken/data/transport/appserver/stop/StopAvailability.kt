package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.ConversationRouteKey
import ca.oculair.baken.data.transport.api.AttachedFeeds
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnState
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf

internal data class DisplayedStop(
    val agent: AgentId,
    val conversation: ConversationId,
    val turn: AppServerTurnId,
    val endpoint: StopEndpoint,
)

internal sealed interface StopAvailability {
    data class Unknown(val route: ConversationRouteKey, val endpoint: StopEndpoint) : StopAvailability
    data object Idle : StopAvailability
    data class Offered(val handle: DisplayedStop) : StopAvailability
}

internal class StopFeed(
    private val endpoint: StopEndpoint,
    private val turns: Flow<Map<AppServerRuntimeScope, ServerTurnState>>,
) {
    fun availability(route: ConversationRouteKey): Flow<StopAvailability> {
        val (agent, conversation) = route
        if (agent.value.isBlank()) return flowOf(StopAvailability.Idle)
        val runtime = AppServerRuntimeScope(agent.value, conversation.value)
        return turns.map { snapshot ->
            when (val state = snapshot[runtime]) {
                is ServerTurnState.Running -> StopAvailability.Offered(DisplayedStop(agent, conversation, state.id, endpoint))
                ServerTurnState.Idle -> StopAvailability.Idle
                else -> StopAvailability.Unknown(route, endpoint)
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun AttachedFeeds.stopAvailability(
    route: ConversationRouteKey,
    feed: (IChannelTransport) -> StopFeed,
): Flow<StopAvailability> = feedTransport(route).distinctUntilChanged().flatMapLatest { feed(it).availability(route) }
