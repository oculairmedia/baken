package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

/** Owns the displayed replies' Stop controls for one desktop controller generation. */
class PresentedConversationStops(
    scope: CoroutineScope,
    transport: IChannelTransport?,
    private val directStop: (ConversationId) -> StateFlow<ChatStop>,
    private val showError: (ConversationId, String) -> Unit,
    private val hold: (suspend (ConversationId) -> suspend (Boolean) -> Unit)? = null,
) {
    private var closed = false

    private val stopJob = transport?.let { SupervisorJob(scope.coroutineContext[Job]) }
    private val stopScope = scope + (stopJob ?: kotlin.coroutines.EmptyCoroutineContext)
    private val chatStops = transport?.let { SessionChatStops(it, stopScope) }
    private val watchedStops = mutableSetOf<ConversationStop>()

    /** The one Stop of this route, shared by the button and Send now; null without a transport. */
    fun stopOwner(agent: AgentId, conversation: ConversationId): ConversationStop? {
        val owner = chatStops?.owner(agent, conversation) ?: return null
        if (watchedStops.add(owner)) {
            stopScope.launch { owner.refusals.collect { showError(conversation, "Could not stop this reply.") } }
        }
        return owner
    }

    /** Observe the control for this route. */
    fun observeStop(agent: AgentId?, conversation: ConversationId?): StateFlow<ChatStop> {
        if (closed) return HIDDEN
        if (agent == null || conversation == null) return HIDDEN
        val owner = stopOwner(agent, conversation) ?: return directStop(conversation)
        return hold?.let(owner::buttonWithQueueHold) ?: owner.button
    }

    /** Retire observation and any pending stop work with the controller. */
    fun close() {
        closed = true
        stopJob?.cancel()
    }
}

private val HIDDEN = kotlinx.coroutines.flow.MutableStateFlow<ChatStop>(ChatStop.Hidden)
