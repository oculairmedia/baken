package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.controller.fanout.AppServerRuntimeEventRouter
import ca.oculair.baken.data.controller.fanout.RuntimeSessionLink
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.ConversationId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Chooses fanout-router vs direct client events for a turn's inbound stream.
 * Kept outside [AppServerTurnEngine] so fanout wiring does not add another
 * cohesion responsibility to that hotspot.
 */
internal class TurnInboundSource(
    private val client: AppServerClient,
    private val eventRouter: AppServerRuntimeEventRouter?,
) {
    /** The router's session link; null on the direct path, which never reconnects. */
    val sessionLink: StateFlow<RuntimeSessionLink>? get() = eventRouter?.sessionLink

    fun subscribe(
        scope: AppServerRuntimeScope,
    ): Pair<String?, Flow<AppServerReceivedFrame>> {
        val router = eventRouter ?: return null to client.events
        val (subId, flow) = router.subscribe(
            AgentId(scope.agentId),
            ConversationId(scope.conversationId),
        )
        return subId to flow
    }

    fun unsubscribe(subscriberId: String?) {
        val id = subscriberId ?: return
        eventRouter?.unsubscribe(id)
    }
}
