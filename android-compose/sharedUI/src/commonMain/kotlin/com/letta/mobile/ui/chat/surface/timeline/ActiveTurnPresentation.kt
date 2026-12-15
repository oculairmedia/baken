package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.letta.mobile.data.presence.ActiveTurnCoordinator
import com.letta.mobile.data.presence.ActiveTurnPhase
import com.letta.mobile.data.chat.runtime.NowActiveStatus
import com.letta.mobile.ui.chat.render.ChatUiState
import com.letta.mobile.ui.shell.nowactive.toNowActiveStatus

/** Projects the canonical turn into a visible chat without platform-owned presentation policy. */
@Composable
fun presentActiveTurn(state: ChatUiState, owner: ActiveTurnCoordinator?): ChatUiState {
    if (owner == null) return state
    val turn by owner.state.collectAsState()
    val status = turn.toNowActiveStatus()
    return state.copy(
        isStreaming = status != NowActiveStatus.Idle,
        isAgentTyping = state.isAgentTyping && turn.phase != ActiveTurnPhase.Idle,
        isCancelling = status == NowActiveStatus.Stopping,
    )
}
