package ca.oculair.baken.ui.chat.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import ca.oculair.baken.data.presence.ActiveTurnCoordinator
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.ui.chat.render.ChatUiState

/** Projects the canonical turn into a visible chat without platform-owned presentation policy. */
@Composable
fun presentActiveTurn(state: ChatUiState, owner: ActiveTurnCoordinator?): ChatUiState {
    if (owner == null) return state
    val turn by owner.state.collectAsState()
    return state.copy(
        isStreaming = turn.phase != ActiveTurnPhase.Idle,
        isAgentTyping = state.isAgentTyping && turn.phase != ActiveTurnPhase.Idle,
        isCancelling = turn.phase == ActiveTurnPhase.Cancelling,
    )
}
