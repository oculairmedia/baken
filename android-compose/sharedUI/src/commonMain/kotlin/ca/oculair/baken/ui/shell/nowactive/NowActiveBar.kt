package ca.oculair.baken.ui.shell.nowactive

import ca.oculair.baken.data.chat.stop.ChatStop

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.graphicsLayer
import ca.oculair.baken.ui.components.foundation.LettaButtonIcon
import ca.oculair.baken.ui.components.foundation.LettaIconButton
import ca.oculair.baken.ui.components.foundation.LettaIconStyle
import ca.oculair.baken.ui.components.foundation.LettaStatusDot
import ca.oculair.baken.ui.components.foundation.lettaClickable
import ca.oculair.baken.ui.components.foundation.lettaInlineTarget
import ca.oculair.baken.ui.theme.tokens.LettaStatusTone
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.presence.ActiveTurnState
import ca.oculair.baken.data.chat.runtime.NowActiveStatus
import ca.oculair.baken.ui.mascot.AgentAvatar
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.decorationMoves

/**
 * The now-active identity — the conversation the user last prompted
 * (sticky across browsing, like now-playing), its agent and its live [status], plus the agent
 * working in another conversation, if any. Platforms derive it from their activity state.
 */
@Immutable
data class NowActiveBarState(
    val conversationTitle: String,
    val agentName: String,
    val agentId: String? = null,
    val status: NowActiveStatus,
    /** Agent working in a conversation OTHER than the pinned one, if any. */
    val backgroundWorkAgentName: String? = null,
)

@Immutable
data class NowActiveBarActions(
    /** Bring the pinned conversation on screen (identity click). */
    val onOpenConversation: () -> Unit,
    /** Jump to the conversation doing background work (chip click). */
    val onJumpToBackgroundWork: () -> Unit,
    /** Exact Stop for hosts that observe the displayed reply. */
    val stop: ChatStop,
) {
    companion object {
        val None = NowActiveBarActions(onOpenConversation = {}, onJumpToBackgroundWork = {}, stop = ChatStop.Hidden)
    }
}

internal object NowActiveBarTags {
    const val IDENTITY = "now_active_identity"
    const val STOP = "now_active_stop"
    const val BACKGROUND_WORK = "now_active_background_work"
}

/** A run is live (and so stoppable) while the agent thinks, streams or is being stopped. */
internal val NowActiveStatus.isLiveRun: Boolean
    get() = this == NowActiveStatus.Thinking || this == NowActiveStatus.Streaming || this == NowActiveStatus.Stopping

/** The words under the agent name; empty while idle. */
private val NowActiveStatus.label: String
    get() = when (this) {
        NowActiveStatus.Idle -> ""
        NowActiveStatus.Thinking -> "thinking…"
        NowActiveStatus.Streaming -> "responding…"
        NowActiveStatus.Stopping -> "stopping…"
        NowActiveStatus.Error -> "needs attention"
    }

/**
 * The header's leading identity block: the agent's avatar, then the conversation title stacked
 * over the agent name and live status. Clicking anywhere brings the pinned conversation on screen.
 */
@Composable
internal fun NowActiveIdentity(state: NowActiveBarState, actions: NowActiveBarActions, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = actions.onOpenConversation)
            .padding(horizontal = LettaDimens.Space.sm, vertical = LettaDimens.Space.xs)
            .testTag(NowActiveBarTags.IDENTITY),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
    ) {
        AgentAvatar(
            agentId = state.agentId,
            name = state.agentName,
            size = LettaDimens.Orb.md,
            cornerRadius = LettaDimens.Radius.sm,
        )
        Column {
            Text(
                text = state.conversationTitle,
                style = LettaTextStyles.labelSemibold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AgentStatusLine(state)
        }
    }
}

@Composable
private fun AgentStatusLine(state: NowActiveBarState) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        Text(
            text = state.agentName,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (state.status == NowActiveStatus.Idle) return@Row
        StatusDot(state.status)
        Text(
            text = state.status.label,
            style = MaterialTheme.typography.labelSmall,
            color = statusColor(state.status),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The header's trailing run controls: the background-work chip and the stop-run button (only
 * while a run is live).
 */
@Composable
internal fun NowActiveRunControls(state: NowActiveBarState, actions: NowActiveBarActions, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        state.backgroundWorkAgentName?.let { name ->
            BackgroundWorkChip(agentName = name, onClick = actions.onJumpToBackgroundWork)
        }
        when (val stop = actions.stop) {
            ChatStop.Hidden -> Unit
            ChatStop.Stopping -> StopRunButton(stopping = true, onClick = {})
            is ChatStop.Offered -> StopRunButton(stopping = false, onClick = stop::press)
        }
    }
}

@Composable
private fun StopRunButton(stopping: Boolean, onClick: () -> Unit) {
    LettaIconButton(
        icon = LettaButtonIcon(
            imageVector = Icons.Outlined.StopCircle,
            contentDescription = if (stopping) "Stopping run" else "Stop run",
            glyph = LettaIconStyle(tint = MaterialTheme.colorScheme.error),
        ),
        onClick = onClick,
        enabled = !stopping,
        modifier = Modifier.testTag(NowActiveBarTags.STOP),
    )
}

@Composable
private fun statusColor(status: NowActiveStatus): Color =
    if (status == NowActiveStatus.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary

@Composable
private fun StatusDot(status: NowActiveStatus) {
    if (!decorationMoves()) {
        LettaStatusDot(if (status == NowActiveStatus.Error) LettaStatusTone.Error else LettaStatusTone.Running)
        return
    }
    val transition = rememberInfiniteTransition(label = "nowActiveDot")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(STATUS_PULSE_MS), RepeatMode.Reverse),
        label = "nowActiveDotAlpha",
    )
    val tone = if (status == NowActiveStatus.Error) LettaStatusTone.Error else LettaStatusTone.Running
    LettaStatusDot(tone, Modifier.graphicsLayer { this.alpha = alpha })
}

@Composable
private fun BackgroundWorkChip(agentName: String, onClick: () -> Unit) {
    val shape = MaterialTheme.shapes.small
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .lettaClickable(role = Role.Button, target = lettaInlineTarget(shape), onClick = onClick)
            .testTag(NowActiveBarTags.BACKGROUND_WORK),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = LettaDimens.Space.md, vertical = LettaDimens.Space.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            StatusDot(NowActiveStatus.Thinking)
            Text(
                text = "$agentName is working",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

private const val STATUS_PULSE_MS = 650

/** Canonical foreground status; errors remain a separate session concern. */
fun ActiveTurnState.toNowActiveStatus(hasError: Boolean = false): NowActiveStatus =
    if (hasError) NowActiveStatus.Error else when (phase) {
        ActiveTurnPhase.Idle -> NowActiveStatus.Idle
        ActiveTurnPhase.Thinking,
        ActiveTurnPhase.ToolExecuting,
        ActiveTurnPhase.AwaitingInput -> NowActiveStatus.Thinking
        ActiveTurnPhase.Cancelling -> NowActiveStatus.Stopping
    }
