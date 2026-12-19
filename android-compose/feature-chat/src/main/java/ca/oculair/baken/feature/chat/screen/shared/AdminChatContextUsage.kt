package ca.oculair.baken.feature.chat.screen.shared

import ca.oculair.baken.data.context.ContextBreakdownLoader
import ca.oculair.baken.data.context.ContextReadingInputs
import ca.oculair.baken.data.context.ContextReadingKey
import ca.oculair.baken.data.context.ContextWindowUsageKey
import ca.oculair.baken.data.context.ContextWindowUsageState
import ca.oculair.baken.data.context.contextUsageStates
import ca.oculair.baken.data.context.readingFor
import ca.oculair.baken.data.context.windowTokensFor
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.repository.modelcontrol.ConversationModelChoices
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * letta-mobile-0ofhc: everything Android's context chip is derived from. All of it is already
 * held by the chat ViewModel; nothing here triggers a read.
 */
internal data class AdminChatContextSources(
    val agentId: String,
    val ui: Flow<ChatUiState>,
    /** The session's latest `context_tokens` per conversation (letta-mobile-r2zo8). */
    val readings: Flow<Map<ContextReadingKey, Int>>,
    val agent: Flow<Agent?>,
    val models: Flow<List<LlmModel>>,
    /** Per-conversation models and windows (host override or this session's switch). */
    val modelSelections: Flow<ConversationModelChoices>,
    /** The session's breakdown owner, the one the drawer card reads. */
    val breakdown: Flow<ContextBreakdownLoader?> = flowOf(null),
)

/** What the model window is drawn from at one instant. */
private data class WindowInputs(
    val agent: Agent?,
    val models: List<LlmModel>,
    val selections: ConversationModelChoices,
)

/**
 * The chip state for the conversation on screen: loaded as soon as the conversation has a
 * reading and its turn has settled, through the shared [contextUsageStates] fold — the same
 * rules desktop runs — rather than on a drawer tap; the session's breakdown replaces the streamed
 * total once it is fetched in the background.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AdminChatContextSources.contextUsage(): Flow<ContextWindowUsageState> {
    val inputs = combine(ui, readings, combine(agent, models, modelSelections, ::WindowInputs)) { state, byConversation, window ->
        inputsFor(state, byConversation, window)
    }
    return breakdown.distinctUntilChanged().flatMapLatest { loader -> inputs.contextUsageStates(loader) }
}

private fun AdminChatContextSources.inputsFor(
    state: ChatUiState,
    byConversation: Map<ContextReadingKey, Int>,
    window: WindowInputs,
): ContextReadingInputs {
    val conversationId = (state.conversationState as? ConversationState.Ready)?.conversationId
    return ContextReadingInputs(
        key = ContextWindowUsageKey(
            agentId = agentId.takeIf { it.isNotBlank() },
            conversationId = conversationId,
            settled = !state.isStreaming && !state.isAgentTyping,
        ),
        contextTokens = byConversation.readingFor(agentId, conversationId),
        windowTokens = window.selections.windowTokensFor(conversationId, window.agent, window.models),
    )
}
