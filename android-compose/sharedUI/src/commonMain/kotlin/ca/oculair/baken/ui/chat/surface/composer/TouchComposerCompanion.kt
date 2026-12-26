package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.theme.ChatRowMotion
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.chat.send.kinds.QueuedKind
import ca.oculair.baken.data.presence.AgentActivityKind
import ca.oculair.baken.data.presence.AgentPresence
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_open_chat
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.surface.timeline.ThinkingStatusText
import ca.oculair.baken.ui.components.disclosure.LettaUnfoldButton
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.mascot.mascotAvailable
import ca.oculair.baken.ui.theme.ChatMotionTokens
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import org.jetbrains.compose.resources.stringResource

/**
 * The agent's mascot above the Touch bar, at its left edge, only
 * while the agent works (legacy ChatComposerCompanion). The row opens as a run starts, the
 * character rises out of the bar with elapsed time and the running tool beside it, and both go
 * when the run is done. The seat stays declared throughout (the page's one companion seat stands
 * over this spot); it is only shown or hidden.
 */
@Composable
internal fun TouchCompanionSlot(model: ComposerModel) {
    if (!LocalComposerCompanion.current) return
    val agentId = model.uiState.agentId
    if (agentId == null || !mascotAvailable(agentId)) {
        // letta-mobile-ckmub.1 (S4): with no mascot the thinking token still sits over the bar,
        // where the legacy composer drew it, not in the timeline.
        ComposerThinkingStatus(model.uiState)
        return
    }
    val presence = LocalMascotRegistry.current.presence[agentId]
    val working = companionWorking(model.uiState, presence)
    val reducedMotion = LocalReducedMotion.current
    val shown by animateFloatAsState(
        targetValue = if (working) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else tween(ChatMotionTokens.DockCollapse.MILLIS),
        label = "touchCompanionShown",
    )
    val anchors = LocalCompanionSeatAnchors.current
    SideEffect { anchors?.pageShown = shown }
    Row(
        Modifier
            .fillMaxWidth()
            .height(TouchComposerDimens.companion * shown)
            .padding(start = TouchComposerDimens.horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.hair),
    ) {
        // The seat keeps its full size and stands on the bar as the row opens around it.
        Box(Modifier.wrapContentHeight(Alignment.Bottom, unbounded = true)) {
            CompanionSeatHere(agentId, model, size = TouchComposerDimens.companion)
        }
        if (shown > 0f) {
            // The rig draws the body below its surface's centre, so the status drops onto the eye line.
            Box(
                Modifier
                    .weight(1f)
                    .padding(top = LettaDimens.Space.sm, end = LettaDimens.Space.lg)
                    .testTag(ComposerTestTags.TOUCH_COMPANION_STATUS),
            ) {
                ThinkingStatusText(
                    messages = model.uiState.messages,
                    delayMessage = model.uiState.a2uiThinkingDelayMessage,
                )
            }
        }
    }
}

/**
 * Whether the composer companion (mascot, elapsed time, status) is on screen right now, so other
 * lines above the composer need not repeat what it says. False on hosts with no mascot.
 */
@Composable
internal fun companionIndicatorShowing(uiState: ChatUiState): Boolean {
    if (!LocalComposerCompanion.current) return false
    val agentId = uiState.agentId
    if (agentId == null || !mascotAvailable(agentId)) {
        // The Touch composer's mascot-less thinking token says it instead (ComposerThinkingStatus).
        return touchStyle() && companionWorking(uiState, presence = null)
    }
    return companionWorking(uiState, LocalMascotRegistry.current.presence[agentId])
}

/**
 * The thinking token over the Touch bar when the agent has no mascot to carry it (legacy
 * ChatComposer's companion status, ThinkingTextToken): "0:12  Thinking…", inset from the screen
 * edges, folding in and out with the run.
 */
@Composable
internal fun ComposerThinkingStatus(uiState: ChatUiState) {
    val reducedMotion = LocalReducedMotion.current
    AnimatedVisibility(
        visible = companionWorking(uiState, presence = null),
        enter = ChatRowMotion(reducedMotion).expansionEnter(),
        exit = ChatRowMotion(reducedMotion).expansionExit(),
        label = "composerThinkingStatus",
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.xs)
                .testTag(ComposerTestTags.TOUCH_COMPANION_STATUS),
        ) {
            ThinkingStatusText(messages = uiState.messages, delayMessage = uiState.a2uiThinkingDelayMessage)
        }
    }
}

/**
 * The companion is up while a turn is live: streaming, typing, an A2UI delay line, or any
 * presence activity other than idle (legacy ChatComposerCompanion used presence; the shared
 * page previously missed a working tool that had not yet flipped isStreaming).
 */
internal fun companionWorking(uiState: ChatUiState, presence: AgentPresence?): Boolean {
    if (uiState.isStreaming || uiState.isAgentTyping) return true
    if (!uiState.a2uiThinkingDelayMessage.isNullOrBlank()) return true
    if (uiState.hasRunnablePrompt()) return true
    val activity = presence?.activity
    return activity != null && activity != AgentActivityKind.IDLE
}

/** Keep the seat up through the idle handoff, not while a paused or remote queue waits. */
private fun ChatUiState.hasRunnablePrompt(): Boolean {
    val conversation = conversationState as? ConversationState.Ready ?: return false
    if (sendQueue.paused || sendQueue.heldByOtherClient) return false
    val head = sendQueue.items.firstOrNull() ?: return false
    return head.conversationId.value == conversation.conversationId && head.kind == QueuedKind.Message && head.failure == null
}

/** The canvas bar's way up to the chat: a chevron at its start (swiping the bar up does the same). */
@Composable
internal fun TouchOpenChatButton(onOpen: () -> Unit) {
    LettaUnfoldButton(
        onClick = onOpen,
        contentDescription = stringResource(Res.string.composer_open_chat),
        modifier = Modifier.size(TouchComposerDimens.actionTarget).testTag(
            if (ca.oculair.baken.ui.chat.surface.touchStyle()) ComposerTestTags.TOUCH_RESTORE else ComposerTestTags.EXPAND),
        glyphSize = TouchComposerDimens.actionIcon,
    )
}
