package com.letta.mobile.ui.chat.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.letta.mobile.data.presence.ActiveTurnCoordinator
import com.letta.mobile.data.presence.ActiveTurnPhase
import com.letta.mobile.ui.chat.render.ChatUiState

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
