package ca.oculair.baken.desktop.chat.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.transport.appserver.stop.SessionChatStops
import ca.oculair.baken.data.transport.appserver.stop.ConversationStop
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.presence.ActiveTurnCoordinator
import ca.oculair.baken.data.presence.ActiveTurnIdentity
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.desktop.chat.DesktopActiveTurnBinding
import ca.oculair.baken.desktop.chat.DesktopChatController
import ca.oculair.baken.desktop.chat.DesktopConversationSummary
import ca.oculair.baken.desktop.chat.DesktopTurnAborter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Owns the displayed replies' Stop controls for one desktop controller generation. */
internal class DesktopReplyStops(
    scope: CoroutineScope,
    transport: IChannelTransport?,
    private val binding: DesktopActiveTurnBinding,
    private val controller: DesktopChatController,
) {
    private var closed = false
    private val gateway get() = controller.activeGateway

    private val stopJob = transport?.let { SupervisorJob(scope.coroutineContext[Job]) }
    private val stopScope = CoroutineScope(scope.coroutineContext + (stopJob ?: kotlin.coroutines.EmptyCoroutineContext))
    private val chatStops = transport?.let { SessionChatStops(it, stopScope) }
    private val watchedStops = mutableSetOf<ConversationStop>()

    private fun stopOwner(conversation: DesktopConversationSummary): ConversationStop? {
        val agent = conversation.agentId?.takeIf(String::isNotBlank) ?: return null
        val owner = chatStops?.owner(AgentId(agent), ConversationId(conversation.id)) ?: return null
        if (watchedStops.add(owner)) {
            stopScope.launch { owner.refusals.collect { controller.showComposerError("Could not stop this reply.") } }
        }
        return owner
    }

    /** Read the current offer without waiting for collection. */
    internal fun currentStop(conversation: DesktopConversationSummary?): ChatStop {
        val selected = conversation ?: return ChatStop.Hidden
        if (closed || selected.agentId.isNullOrBlank()) return ChatStop.Hidden
        return stopOwner(selected)?.button?.value ?: directStop(selected)
    }

    /** Observe changes to this conversation's Stop. */
    internal fun observeStop(conversation: DesktopConversationSummary?): Flow<ChatStop> {
        if (closed || conversation?.agentId.isNullOrBlank()) return flowOf(ChatStop.Hidden)
        val selected = checkNotNull(conversation)
        return stopOwner(selected)?.button ?: controller.activeTurnStates.map { directStop(selected) }
    }

    private fun directStop(conversation: DesktopConversationSummary): ChatStop {
        val aborter = gateway as? DesktopTurnAborter ?: return ChatStop.Hidden
        val coordinator = controller.activeTurnCoordinator(conversation.id) ?: return ChatStop.Hidden
        val captured = coordinator.state.value
        if (captured.phase == ActiveTurnPhase.Idle) return ChatStop.Hidden
        if (captured.phase == ActiveTurnPhase.Cancelling) return ChatStop.Stopping
        val identity = captured.stopIdentity() ?: return ChatStop.Hidden
        return object : ChatStop.Offered {
            override fun press() {
                if (!closed && gateway === aborter) interruptDirect(coordinator, captured, identity, aborter)
            }
        }
    }

    private fun ca.oculair.baken.data.presence.ActiveTurnState.stopIdentity(): ActiveTurnIdentity? {
        val run = runId ?: return null
        val turn = turnId ?: return null
        return ActiveTurnIdentity(run, turn)
    }

    private fun interruptDirect(
        coordinator: ActiveTurnCoordinator,
        captured: ca.oculair.baken.data.presence.ActiveTurnState,
        turn: ActiveTurnIdentity,
        aborter: DesktopTurnAborter,
    ) {
        coordinator.interrupt(turn, java.util.UUID.randomUUID().toString()) {
            binding.abortCaptured(captured, turn, aborter)
        }
    }

    /** Retire observation and any pending stop work with the controller. */
    fun close() {
        closed = true
        stopJob?.cancel()
    }
}
