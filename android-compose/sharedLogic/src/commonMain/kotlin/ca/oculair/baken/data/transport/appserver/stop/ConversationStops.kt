package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.chat.stop.RunningReplyStop
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.ConversationRouteKey
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnObservation
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject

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

/** Send now's Stop: the one the button shows, or [RunningReplyStop.Unknown] when this route has none. */
fun stopRunningReplyWith(owner: (ConversationId) -> ConversationStop?): suspend (ConversationId) -> RunningReplyStop =
    { conversation -> owner(conversation)?.stopRunning() ?: RunningReplyStop.Unknown }

/** Keeps one Stop controller per conversation for the lifetime of a connection. */
internal class ConversationStops internal constructor(
    private val scope: CoroutineScope,
    private val available: (ConversationRouteKey) -> Flow<StopAvailability>,
) {
    private val lock = SynchronizedObject()
    private val owners = mutableMapOf<ConversationRouteKey, ConversationStop>()

    /** Returns the same control each time this conversation is opened. */
    fun owner(agent: AgentId, conversation: ConversationId): ConversationStop = synchronized(lock) {
        val route = agent to conversation
        owners.getOrPut(route) { ConversationStop(conversation, StopController(scope, available(route))) }
    }
}

/** Binds a host's exact turn commands and read-only status refresh to this connection. */
internal fun createConversationStops(
    scope: CoroutineScope,
    observation: ServerTurnObservation,
    adminRpc: suspend (String, JsonObject) -> AdminRpcResponse,
    sync: suspend (AppServerCommand.Sync) -> Unit,
): ConversationStops {
    val endpoint = ChannelStopEndpoint(adminRpc) { agent, conversation ->
        sync(AppServerCommand.Sync(
            runtime = AppServerRuntimeScope(agent.value, conversation.value),
            recoverApprovals = false,
            forceDeviceStatus = false,
            resumeInterruptedTurn = false,
        ))
    }
    return ConversationStops(scope, StopFeed(endpoint, observation.runningServerTurns)::availability)
}
