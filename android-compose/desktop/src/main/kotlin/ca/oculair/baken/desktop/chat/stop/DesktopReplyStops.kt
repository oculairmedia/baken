package ca.oculair.baken.desktop.chat.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.stop.ConversationStop
import ca.oculair.baken.data.transport.appserver.stop.SessionChatStops
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

/** Owns the displayed replies' Stop controls for one desktop controller generation. */
internal class DesktopReplyStops(
    scope: CoroutineScope,
    transport: IChannelTransport?,
    private val directStop: (ConversationId) -> StateFlow<ChatStop>,
    private val showError: (String) -> Unit,
) {
    private var closed = false

    private val stopJob = transport?.let { SupervisorJob(scope.coroutineContext[Job]) }
    private val stopScope = scope + (stopJob ?: kotlin.coroutines.EmptyCoroutineContext)
    private val chatStops = transport?.let { SessionChatStops(it, stopScope) }
    private val watchedStops = mutableSetOf<ConversationStop>()

    private fun stopOwner(agent: AgentId, conversation: ConversationId): ConversationStop? {
        val owner = chatStops?.owner(agent, conversation) ?: return null
        if (watchedStops.add(owner)) {
            stopScope.launch { owner.refusals.collect { showError("Could not stop this reply.") } }
        }
        return owner
    }

    /** Observe the control for this route. */
    fun observeStop(agent: AgentId?, conversation: ConversationId?): StateFlow<ChatStop> {
        if (closed) return HIDDEN
        if (agent == null || conversation == null) return HIDDEN
        return stopOwner(agent, conversation)?.button ?: directStop(conversation)
    }

    /** Retire observation and any pending stop work with the controller. */
    fun close() {
        closed = true
        stopJob?.cancel()
    }
}

private val HIDDEN = kotlinx.coroutines.flow.MutableStateFlow<ChatStop>(ChatStop.Hidden)
