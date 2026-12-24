package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.flow.DerivedStateFlow
import ca.oculair.baken.desktop.chat.stop.DesktopReplyStops
import kotlinx.coroutines.flow.map

import java.lang.AutoCloseable

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.presence.ActiveTurnCoordinator
import ca.oculair.baken.data.presence.ActiveTurnIdentity
import ca.oculair.baken.data.presence.ActiveTurnRuntimeEvent
import ca.oculair.baken.data.presence.ActiveTurnSession
import ca.oculair.baken.data.presence.ActiveTurnTerminalKind
import ca.oculair.baken.runtime.RunId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Desktop scope conversion only; the shared session owns all event and effect bookkeeping. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class DesktopActiveTurnBinding(
    private val scope: CoroutineScope,
    private val registry: ca.oculair.baken.data.presence.ConversationRunRegistry?,
    private val thinking: StateFlow<String?> = kotlinx.coroutines.flow.MutableStateFlow(null),
    onLocalClear: (String) -> Unit,
) : AutoCloseable {
    constructor(scope: CoroutineScope, onLocalClear: (String) -> Unit) : this(scope, null, onLocalClear = onLocalClear)
    private val sessions = kotlinx.coroutines.flow.MutableStateFlow<ActiveTurnSession?>(null)
    private var sessionJob: kotlinx.coroutines.Job? = null
    val hasSession get() = sessions.value != null
    fun bindSessions(source: StateFlow<ActiveTurnSession?>) {
        sessionJob?.cancel()
        sessions.value = source.value
        sessionJob = scope.launch { source.collect { sessions.value = it } }
    }
    private val fallback = lazy { ActiveTurnSession(scope) }
    private val session get() = sessions.value ?: fallback.value
    val states = DerivedStateFlow(
        sessions.flatMapLatest { (it ?: fallback.value).states }.map { values -> values.mapKeys { it.key.value } },
    ) {
        session.states.value.mapKeys { it.key.value }
    }
    val streamingConversationId = foregroundConversation { it.phase != ca.oculair.baken.data.presence.ActiveTurnPhase.Idle }
    val cancellingConversationId = foregroundConversation { it.phase == ca.oculair.baken.data.presence.ActiveTurnPhase.Cancelling }
    private fun foregroundConversation(
        accept: (ca.oculair.baken.data.presence.ActiveTurnState) -> Boolean,
    ): StateFlow<String?> {
        return DerivedStateFlow(states.map { turns -> turns.values.firstOrNull(accept)?.conversationId?.value }) {
            states.value.values.firstOrNull(accept)?.conversationId?.value
        }
    }
    val thinkingConversationId = DerivedStateFlow(combine(states, thinking) { turns, candidate ->
        projectThinking(turns, candidate?.let(::ConversationId))
    }) { projectThinking(states.value, thinking.value?.let(::ConversationId)) }
    private fun projectThinking(
        turns: Map<String, ca.oculair.baken.data.presence.ActiveTurnState>,
        candidate: ConversationId?,
    ): String? {
        if (!hasSession) return candidate?.value
        return candidate?.takeIf { turns[it.value]?.phase == ca.oculair.baken.data.presence.ActiveTurnPhase.Thinking }?.value
    }
    private val clearObserver = scope.launch {
        var previous = emptyMap<String, ca.oculair.baken.data.presence.ActiveTurnState>()
        states.collect { turns ->
            registry?.let(session::bindRegistry)
            turns.filter { (key, value) -> previous[key] != value }.values.forEach { turn ->
                if (session.outcomes[turn.conversationId] == ActiveTurnTerminalKind.LocalClear)
                    onLocalClear(turn.conversationId.value)
            }
            previous = turns
        }
    }
    fun owner(conversationId: ConversationId, agentId: AgentId): ActiveTurnCoordinator =
        session.owner(conversationId, agentId)
    fun owner(conversation: DesktopConversationSummary): ActiveTurnCoordinator? {
        val agent = conversation.agentId ?: return null
        return owner(ConversationId(conversation.id), AgentId(agent))
    }
    fun start(conversationId: ConversationId, agentId: AgentId, turn: ActiveTurnIdentity) =
        session.start(conversationId, agentId, turn)
    fun terminate(conversationId: ConversationId, turn: ActiveTurnIdentity, kind: ActiveTurnTerminalKind) =
        session.terminate(conversationId, turn, kind)
    fun onEvent(event: ScopedDesktopRuntimeEvent) = session.onEvent(ActiveTurnRuntimeEvent(
        ConversationId(event.conversationId), AgentId(event.agentId), event.payload,
        event.runId?.let(::RunId), event.serverRunId?.let(::RunId),
    ))
    suspend fun serverRunId(conversationId: ConversationId, turn: ActiveTurnIdentity): String? =
        session.serverRunId(conversationId, turn)
    suspend fun reconcile(conversation: DesktopConversationSummary) {
        val agent = conversation.agentId ?: return
        session.reconcile(ConversationId(conversation.id), AgentId(agent))
    }
    suspend fun abortCaptured(
        captured: ca.oculair.baken.data.presence.ActiveTurnState,
        turn: ActiveTurnIdentity,
        aborter: DesktopTurnAborter?,
    ): Boolean {
        val conversation = captured.conversationId
        return when {
            aborter is DesktopAppServerChatGateway -> aborter.abortConversationTurn(
                conversation, session.serverRunId(conversation, turn)?.let(::DesktopRunId),
            )
            else -> aborter?.abortConversationTurn(conversation.value) ?: false
        }
    }
    fun delete(conversation: ConversationId, behavior: ca.oculair.baken.data.chat.runtime.ConversationDeleteBehavior) {
        if (behavior == ca.oculair.baken.data.chat.runtime.ConversationDeleteBehavior.Permanent) session.delete(conversation)
    }
    override fun close() {
        sessionJob?.cancel()
        clearObserver.cancel()
        if (fallback.isInitialized()) fallback.value.close()
    }
}

/** Resolve the conversation summary at the desktop boundary. */
internal fun DesktopReplyStops.observeStop(conversation: DesktopConversationSummary?) = observeStop(
    conversation?.agentId?.takeIf(String::isNotBlank)?.let(::AgentId),
    conversation?.id?.let(::ConversationId),
)

/** Read the offer immediately for an action, without starting observation. */
internal fun DesktopReplyStops.currentStop(conversation: DesktopConversationSummary?) = observeStop(conversation).value

/** Project the direct App Server's captured controls. */
internal fun DesktopChatController.directStop(conversation: ConversationId, binding: DesktopActiveTurnBinding) =
    DerivedStateFlow(activeTurnStates.map { captureDirectStop(conversation, binding) }) {
        captureDirectStop(conversation, binding)
    }

private fun DesktopChatController.captureDirectStop(conversation: ConversationId, binding: DesktopActiveTurnBinding): ChatStop {
    val aborter = activeGateway as? DesktopTurnAborter ?: return ChatStop.Hidden
    val coordinator = activeTurnCoordinator(conversation.value) ?: return ChatStop.Hidden
    val captured = coordinator.state.value
    return when (captured.phase) {
        ca.oculair.baken.data.presence.ActiveTurnPhase.Idle -> ChatStop.Hidden
        ca.oculair.baken.data.presence.ActiveTurnPhase.Cancelling -> ChatStop.Stopping
        else -> capturedOffer(binding, coordinator, captured, aborter)
    }
}

private fun DesktopChatController.capturedOffer(
    binding: DesktopActiveTurnBinding,
    coordinator: ca.oculair.baken.data.presence.ActiveTurnCoordinator,
    captured: ca.oculair.baken.data.presence.ActiveTurnState,
    aborter: DesktopTurnAborter,
): ChatStop {
    val turn = ActiveTurnIdentity(captured.runId ?: return ChatStop.Hidden, captured.turnId ?: return ChatStop.Hidden)
    return object : ChatStop.Offered {
        override fun press() {
            if (closed || activeGateway !== aborter) return
            coordinator.interrupt(turn, java.util.UUID.randomUUID().toString()) {
                binding.abortCaptured(captured, turn, aborter)
            }
        }
    }
}
