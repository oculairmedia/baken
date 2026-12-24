package ca.oculair.baken.desktop

import ca.oculair.baken.desktop.chat.currentStop
import ca.oculair.baken.desktop.chat.observeStop
import androidx.compose.runtime.key
import androidx.compose.runtime.remember

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import ca.oculair.baken.data.chat.runtime.nowActiveStatus
import ca.oculair.baken.data.presence.ActiveTurnState
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.ui.shell.nowactive.toNowActiveStatus
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.desktop.chat.DesktopChatController
import ca.oculair.baken.desktop.chat.DesktopChatSurfaceState
import ca.oculair.baken.ui.shell.nowactive.NowActiveBarActions
import ca.oculair.baken.ui.shell.nowactive.NowActiveBarState

/**
 * Binding only (letta-mobile-ckmub.3.14): the shared now-active identity and run controls
 * (`ui/shell/nowactive/NowActiveBar.kt`) draw in the window header; this file maps the desktop
 * chat controller's activity state onto them.
 */
@Immutable
internal data class NowActiveBarHostState(
    val thinkingConversationId: String?,
    val isStreamingReplySelected: Boolean,
)

@Immutable
internal data class NowActiveBarHostActions(
    /** Select + reveal the given conversation (identity block and work chip). */
    val onOpenConversation: (String) -> Unit,
)

/** Result of pinning a conversation for the header identity block: which
 * conversation it is (so callers can scope actions to it) plus the state to
 * render. */
@Immutable
internal data class NowActiveBarPin(
    val conversationId: String,
    val state: NowActiveBarState,
)

/** Derive the selected chat's header identity while retaining background-work attribution. */
internal fun deriveNowActiveBarPin(
    ownerConversationId: ConversationId?,
    streamingId: String?,
    cancellingId: String?,
    chatState: DesktopChatSurfaceState,
    host: NowActiveBarHostState,
    activeTurn: ActiveTurnState? = null,
): NowActiveBarPin? {
    val barConversation = chatState.conversations.firstOrNull { it.id == ownerConversationId?.value } ?: return null
    return NowActiveBarPin(
        conversationId = barConversation.id,
        state = NowActiveBarState(
            conversationTitle = barConversation.title,
            agentName = barConversation.agentName,
            agentId = barConversation.agentId,
            status = activeTurn?.takeIf { it.conversationId.value == barConversation.id &&
                it.agentId.value == barConversation.agentId }?.toNowActiveStatus(
                hasError = chatState.selectedConversationId == barConversation.id && chatState.errorMessage != null,
            ) ?: nowActiveStatus(
                isThinking = host.thinkingConversationId == barConversation.id,
                isStreaming = host.isStreamingReplySelected && streamingId == barConversation.id,
                hasError = chatState.selectedConversationId == barConversation.id && chatState.errorMessage != null,
                isStopping = cancellingId == barConversation.id,
            ),
            backgroundWorkAgentName = listOfNotNull(host.thinkingConversationId, streamingId)
                .firstOrNull { it != barConversation.id }
                ?.let { tid -> chatState.conversations.firstOrNull { it.id == tid }?.agentName },
        ),
    )
}

/** Identity block state + click handlers ready for the header chrome to render. */
@Immutable
internal data class DesktopHeaderIdentity(
    val state: NowActiveBarState?,
    val actions: NowActiveBarActions,
)

/**
 * State provider (no UI of its own): derives the pinned conversation and live status from
 * controller state; the header chrome (see [DesktopJewelWindow]) renders it with the shared
 * now-active composables, letta-mobile-3arhe.1.
 */
@Composable
internal fun DesktopNowActiveBarHost(
    chatController: DesktopChatController,
    chatState: DesktopChatSurfaceState,
    ownerConversationId: ConversationId?,
    host: NowActiveBarHostState,
    actions: NowActiveBarHostActions,
): DesktopHeaderIdentity {
    val turns by chatController.activeTurnStates.collectAsState()
    val backgroundHint = host.thinkingConversationId
    val selected = chatState.conversations.firstOrNull { it.id == ownerConversationId?.value }
    val turn = turns[ownerConversationId?.value] ?: selected?.agentId?.let { agent ->
        ActiveTurnState(ConversationId(selected.id), AgentId(agent))
    }
    val background = turns.values.firstOrNull {
        it.phase != ActiveTurnPhase.Idle && it.conversationId != ownerConversationId
    }?.conversationId?.value ?: backgroundHint?.takeIf { turns[it]?.phase != null && turns[it]?.phase != ActiveTurnPhase.Idle }
    val pin = deriveNowActiveBarPin(ownerConversationId, null, null, chatState,
        NowActiveBarHostState(background, false), turn)
        ?: return DesktopHeaderIdentity(state = null, actions = NowActiveBarActions.None)
    val stop = key(chatController, selected?.agentId, selected?.id) {
        val flow = remember { chatController.stops.observeStop(selected) }
        flow.collectAsState(initial = chatController.stops.currentStop(selected)).value
    }
    return DesktopHeaderIdentity(
        state = pin.state,
        actions = NowActiveBarActions(
            onOpenConversation = { actions.onOpenConversation(pin.conversationId) },
            onJumpToBackgroundWork = {
                background?.let(actions.onOpenConversation)
            },
            stop = stop,
        ),
    )
}
