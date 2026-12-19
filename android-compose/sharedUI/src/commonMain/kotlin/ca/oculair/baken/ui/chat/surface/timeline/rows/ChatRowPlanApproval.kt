package ca.oculair.baken.ui.chat.surface.timeline.rows

import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import ca.oculair.baken.ui.theme.ChatRowInsetShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.model.PlanApproval
import ca.oculair.baken.data.model.PlanPreview
import ca.oculair.baken.data.model.UiApprovalRequest
import ca.oculair.baken.data.model.UiApprovalToolCall
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.rows_plan_approve
import ca.oculair.baken.sharedui.resources.rows_plan_feedback_placeholder
import ca.oculair.baken.sharedui.resources.rows_plan_keep_planning
import ca.oculair.baken.sharedui.resources.rows_plan_reject_title
import ca.oculair.baken.sharedui.resources.rows_plan_title
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.markdown.SharedMarkdownText
import ca.oculair.baken.ui.theme.LettaDimens
import org.jetbrains.compose.resources.stringResource

// letta-mobile-8fq4j: ExitPlanMode's plan card, and the plan a write to a plans file proposes,
// for every host from this one renderer (the timeline row's approval slot and the Touch canvas's
// input tray both draw ApprovalRequestCard). Mirrors the official Letta desktop app (0.34.10):
// "Ready to code? Here is your plan:" over the rendered markdown, decided with "Approve plan", or
// "Keep planning" with optional feedback for the agent (the owner-approved mockup's labels for the
// reference's Approve / Reject). The reference offers no other choice (no "approve and switch
// permission mode"), so neither does this card.

private val PlanRejectCopy = RejectCopy(
    title = Res.string.rows_plan_reject_title,
    placeholder = Res.string.rows_plan_feedback_placeholder,
    approve = Res.string.rows_plan_approve,
    reject = Res.string.rows_plan_keep_planning,
)

/**
 * The plan card for a parked ExitPlanMode call: the plan, then "Approve plan" (closing the call with its
 * own arguments as `updated_input`, [PlanApproval.approveReason]) or "Keep planning" with optional
 * feedback. Returns false (renders nothing) when [approval] holds no ExitPlanMode call.
 */
@Composable
internal fun ExitPlanModeCard(approval: UiApprovalRequest, decider: ApprovalDecider): Boolean {
    val toolCall = approval.toolCalls.firstOrNull { PlanApproval.isExitPlanMode(it.name) } ?: return false
    val plan = remember(toolCall.arguments) { PlanApproval.preview(toolCall.name, toolCall.arguments) } ?: return false
    // Only the ExitPlanMode call's id: other bundled calls must not be decoded as the gate.
    val toolCallIds = remember(toolCall.toolCallId) { listOf(toolCall.toolCallId) }
    val approveReason = remember(toolCall.arguments) { PlanApproval.approveReason(toolCall.arguments) }
    ApprovalChrome(title = stringResource(Res.string.rows_plan_title), icon = LettaIcons.ListIcon) {
        PlanPreviewBlock(plan)
        if (decider.submit != null) {
            ApprovalDecisionButtons(toolCallIds, decider, approveReason = approveReason, rejectCopy = PlanRejectCopy)
        }
    }
    return true
}

/**
 * The plan [toolCall] writes, when it writes to a plans file (the reference's `PlanWritePreview`);
 * nothing for any other call. ExitPlanMode's own card draws its plan, so it is skipped here.
 */
@Composable
internal fun PlanWritePreview(toolCall: UiApprovalToolCall) {
    if (PlanApproval.isExitPlanMode(toolCall.name)) return
    val plan = remember(toolCall.name, toolCall.arguments) { PlanApproval.preview(toolCall.name, toolCall.arguments) } ?: return
    Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
        Text(
            text = stringResource(Res.string.rows_plan_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PlanPreviewBlock(plan)
    }
}

/** The plan's file (shortened) over its rendered markdown, in a bordered block. */
@Composable
private fun PlanPreviewBlock(plan: PlanPreview) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(ChatRowTestTags.APPROVAL_PLAN),
        shape = ChatRowInsetShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(LettaDimens.Stroke.hairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(LettaDimens.Space.md),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            plan.shortFilePath?.let { path ->
                Text(
                    text = path,
                    style = LettaTextStyles.monoLabel,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SharedMarkdownText(text = plan.content)
        }
    }
}
