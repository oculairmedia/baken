package ca.oculair.baken.feature.chat.screen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import ca.oculair.baken.data.clientstore.compactionDismissals as dismissals
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ca.oculair.baken.data.context.limit.AgentContextRoutes
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.ui.context.AgentContextCardBinding
import ca.oculair.baken.ui.context.AgentContextSession
import ca.oculair.baken.ui.context.ContextConversationFocus
import ca.oculair.baken.ui.context.ContextWindowSources
import ca.oculair.baken.ui.context.FocusedAgentContextCard
import ca.oculair.baken.ui.notify.LocalAttentionPrefs

/** Bind the drawer and composer to the same active graph. */
@Composable
internal fun AndroidAgentContextCard(state: AgentScaffoldRuntimeState, content: (@Composable () -> Unit)? = null) {
    val viewModel = state.params.viewModel
    val agent by viewModel.activeAgent.collectAsStateWithLifecycle()
    if (agent == null) return content?.invoke() ?: Unit
    val graph by viewModel.sessionGraph.collectAsStateWithLifecycle()
    val selections by viewModel.conversationModelSelections.collectAsStateWithLifecycle()
    val attention = LocalAttentionPrefs.current
    val picker = state.params.modelPicker
    val binding = remember(graph, picker, attention) {
        val routes = AgentContextRoutes(AdminRpcInvoker.overTransport { graph.channelTransport }) { null }
        AgentContextCardBinding(AgentContextSession(graph.contextTokenReadings, graph.contextBreakdown, routes).cardDeps(attention), picker)
    }
    val focus = ContextConversationFocus(
        agentId = state.agentIdValue, conversationId = state.conversationId,
        turnRunning = ca.oculair.baken.ui.context.replyActive(
            state.uiState.isStreaming || state.uiState.isAgentTyping,
            viewModel.chatStop.collectAsStateWithLifecycle().value, state.uiState.runPhase?.isBusy == true,
        ),
        picksTargetConversation = viewModel.modelPicksTargetConversation(),
    )
    val window = ContextWindowSources(listOfNotNull(agent), state.availableModels, selections)
    if (content == null) FocusedAgentContextCard(binding, focus, window, modelLabel = null)
    else ca.oculair.baken.ui.context.ProvideChatCompaction(
        binding.deps, focus, remember(graph) { dismissals(graph.channelTransport) }, content)
}
