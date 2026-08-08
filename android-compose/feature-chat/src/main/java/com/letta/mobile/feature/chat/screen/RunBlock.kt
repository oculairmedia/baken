package com.letta.mobile.feature.chat.screen

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.model.UiApprovalRequest
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.model.UiToolCall
import com.letta.mobile.ui.common.GroupPosition
import com.letta.mobile.ui.components.rememberReducedMotionEnabled
import com.letta.mobile.ui.preview.LettaPreviewFrame
import androidx.compose.ui.tooling.preview.PreviewLightDark
import com.letta.mobile.ui.theme.LettaChatTheme
import com.letta.mobile.ui.theme.chatDimens
import com.letta.mobile.ui.theme.chatShapes
import com.letta.mobile.data.chat.projection.StepDotIcon
import com.letta.mobile.ui.chat.render.runStepDotColor
import com.letta.mobile.data.chat.projection.runStepDotIcon

/**
 * Kill switch for projected tool timeline rendering in RunBlock.
 * Defaults to LEGACY (false). Bead .14 will persist this value.
 */
val LocalUseProjectedToolTimeline = compositionLocalOf { false }

/**
 * Width of the timeline gutter on the left of a run block. Sized to fit a
 * dot icon plus a small breathing margin; the vertical line passes through
 * the centre of the gutter.
 */
private val RunGutterWidth = 12.dp

/** Diameter of the per-step indicator dot painted in the gutter. */
private val StepDotSize = 3.dp

/** Stroke width of the run identity rule drawn through the step dots. */
private val RunIdentityLineWidth = 1.dp

/** Dot pattern for the run identity rule so it reads as a guide, not a border. */
private val RunIdentityDotLength = 1.dp
private val RunIdentityDotGap = 4.dp

/** Center offset for step dots on regular assistant/reasoning rows. */
private val DefaultStepDotCenterY = 17.dp

/**
 * Tool-call rows render directly as a tool card, whose first meaningful text
 * row sits lower than plain assistant/reasoning content. Anchor the bead to
 * that card header instead of the generic text row.
 */
private val ToolCallStepDotCenterY = 25.5f.dp

/**
 * Compact grouped tool-call cards render directly in the run row instead of
 * through the normal chat-message wrapper, so their first text line sits much
 * closer to the top. Keep this dot on that first-line midline.
 */
internal val CompactToolCallGroupStepDotCenterY = 18.dp

internal object RunBlockTestTags {
    fun dot(stepKey: String) = "run-dot-$stepKey"
}

/**
 * Renders a contiguous run of assistant messages sharing a `runId` as a
 * single grouped block with a timeline gutter on the left. The gutter holds
 * one [StepDotIcon]-classified dot per message and a vertical line that
 * connects them.
 *
 * Collapsing the run hides every step except the last one. The last step
 * stays visible so the user can see the run's final outcome at a glance and
 * still expand for full detail.
 *
 * @param messages messages in **chat order** (oldest first within the run).
 *        The render order matches.
 * @param collapsed when true, only the last (most recent) message renders
 *        in the gutter, with a "+N more" affordance.
 * @param onToggleCollapsed click handler for the run header chevron.
 * @param renderRow factory that renders one message inside the run with
 *        the supplied [GroupPosition] and a row-level [Modifier] that the
 *        caller should apply to its bubble container so the gutter aligns.
 *
 * Measurement strategy: each row owns its gutter dot and line segments using
 * deterministic per-role anchors. The block deliberately avoids an overlay
 * `onGloballyPositioned` map, so streaming appends cannot produce a first-frame
 * y=0 dot or remeasure existing step positions.
 *
 * letta-mobile-m772.2 / m772.3 / m772.4 (collapse) / m772.9 (gutter centring)
 * / m772.10 (single-message short circuit handled at grouping layer).
 */
@Composable
internal fun RunBlock(
    messages: List<UiMessage>,
    collapsed: Boolean,
    onToggleCollapsed: () -> Unit,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    activeApprovalRequestId: String? = null,
    onApprovalDecision: ((String, List<String>, Boolean, String?) -> Unit)? = null,
    chatMode: String = "interactive",
    renderRow: @Composable (
        message: UiMessage,
        position: GroupPosition,
        rowModifier: Modifier,
    ) -> Unit,
) {
    if (messages.isEmpty()) return

    // letta-mobile-7kpxn (polish audit): honour the reduced-motion contract on
    // the run expand/collapse the same way the tool-card lifecycle does â€” when
    // the OS animation scale is 0, swap instantly instead of playing the ramp.
    val reducedMotion = rememberReducedMotionEnabled()
    val useProjectedTimeline = LocalUseProjectedToolTimeline.current

    // Stable run keys can also wrap one message. The disclosure still renders
    // for that work, while the body avoids a degenerate one-dot gutter below.
    val activity = remember(messages, isStreaming) {
        projectRunActivity(messages, isStreaming)
    } ?: return
    // Active work is not a complete disclosure body yet. Ignore a stale
    // auto-collapse flag until completion without mutating the caller-owned
    // expansion state.
    val collapsible = messages.size > 1
    // letta-mobile-tz1sp (refined Simple projection): Aether's post-turn shape
    // collapses the disclosure once the run has settled so the assistant prose
    // is the primary surface. We track the user's "I want this expanded"
    // override locally so the Simple auto-fold defaults new runs while still
    // honouring an explicit tap-to-expand. Interactive/Debug keep the prior
    // caller-owned `collapsed` semantics across the same boundary.
    var userExpandedOverride by remember(messages) { mutableStateOf(false) }
    val effectiveCollapsed = when {
        !collapsible -> false
        activity.isActive -> false
        chatMode == "simple" -> !userExpandedOverride
        else -> collapsed
    }
    val toggleCollapsed: () -> Unit = {
        if (chatMode == "simple") {
            userExpandedOverride = !userExpandedOverride
        } else {
            onToggleCollapsed()
        }
    }

    val runIdentityColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.24f)

    // Keep the run container height static from Compose's perspective. Lazy
    // timeline recycling and manual tool-output expansion must not replay run
    // entrance motion or animate the entire block around the user's scroll
    // position.
    Column(
        modifier = modifier
            .fillMaxWidth(),
    ) {
        RunActivityDisclosure(
            activity = activity,
            collapsed = effectiveCollapsed,
            collapsible = collapsible,
            onToggleCollapsed = toggleCollapsed,
            chatMode = chatMode,
        )

        // Keep the historical one-step geometry: the disclosure is additive,
        // but a single message still has no degenerate gutter or connector.
        //
        // Exception (letta-mobile-8kdjm.7): under the projected timeline a lone tool-call
        // message must still reach the timeline rather than fall out to a legacy row —
        // otherwise a one-tool-call turn shows none of the new presentation. Non-tool
        // single messages keep the original short circuit.
        val singleToolCallGoesToTimeline = useProjectedTimeline &&
            messages.size == 1 &&
            messages.single().isRunCompactableToolCallMessage()
        if (messages.size == 1 && !singleToolCallGoesToTimeline) {
            renderRow(messages.single(), GroupPosition.None, Modifier.fillMaxWidth())
            return@Column
        }

        Box(modifier = Modifier.fillMaxWidth()) {
            // Timeline gutter â€” drawn behind the rows so the vertical rule
            // passes through every dot. Sized via the same Column so its
            // height tracks the rendered messages exactly.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 0.dp),
            ) {
                // letta-mobile-d2z6: render *all* messages inside a single
                // expand/collapse container. Previously the tail (last
                // message) was drawn outside the AnimatedVisibility so it
                // remained visible when collapsed. That arrangement caused
                // a structural swap mid-stream: when a new sibling landed,
                // the previous tail jumped from the always-visible block
                // into the AnimatedVisibility block, triggering a fresh
                // expandVertically animation and the visible bubble
                // movement Emmanuel reported. Treating "the visible set"
                // uniformly removes that swap entirely â€” when collapsed we
                // simply render only `messages.last()`; when expanded we
                // render the whole run.
                //
                // Motion restoration: wrap the visible-step Column in
                // AnimatedContent keyed on `collapsed` only (NOT on
                // `messages`), so user-driven expand/collapse plays the
                // canonical ChatMotion ramp while streaming updates flow
                // through the inner lambda without re-triggering the
                // transition. Mirrors the pattern in ToolOutputRenderer
                // (single source of truth for expand/collapse motion).
                AnimatedContent(
                    targetState = effectiveCollapsed,
                    transitionSpec = {
                        if (reducedMotion) {
                            (ChatMotion.instantEnter() togetherWith ChatMotion.instantExit())
                                .using(SizeTransform(clip = true) { _, _ -> ChatMotion.instantSizeSpec })
                        } else {
                            (ChatMotion.expandEnter() togetherWith ChatMotion.expandExit())
                                .using(SizeTransform(clip = true) { _, _ -> ChatMotion.contentSizeSpec })
                        }
                    },
                    label = "RunBlockExpandCollapse",
                ) { isCollapsed ->
                    RunBlockStepsColumn(
                        messages = messages,
                        isCollapsed = isCollapsed,
                        useProjectedTimeline = useProjectedTimeline,
                        runIdentityColor = runIdentityColor,
                        isStreaming = isStreaming,
                        activeApprovalRequestId = activeApprovalRequestId,
                        onApprovalDecision = onApprovalDecision,
                        renderRow = renderRow,
                    )
                }
            }
        }
    }
}

/**
 * Renders the per-step rows inside a [RunBlock] (the visible-steps Column
 * that lives under the expand/collapse [AnimatedContent]). Extracted so the
 * preview-only slim wrapper can reuse it without duplicating the loop body.
 *
 * Production behavior is unchanged: this helper is called from exactly the
 * same place [RunBlock] used to inline the loop, with the same parameters
 * (the `AnimatedContent` wrapper stays in [RunBlock]).
 */
@Composable
private fun RunBlockStepsColumn(
    messages: List<UiMessage>,
    isCollapsed: Boolean,
    useProjectedTimeline: Boolean,
    runIdentityColor: androidx.compose.ui.graphics.Color,
    isStreaming: Boolean,
    activeApprovalRequestId: String?,
    onApprovalDecision: ((String, List<String>, Boolean, String?) -> Unit)?,
    renderRow: @Composable (
        message: UiMessage,
        position: GroupPosition,
        rowModifier: Modifier,
    ) -> Unit,
) {
    val visibleMessages = if (isCollapsed) {
        listOf(selectCollapsedPreview(messages))
    } else {
        messages
    }
    val visibleSteps = remember(visibleMessages, useProjectedTimeline) {
        compactRunToolCallSteps(visibleMessages, groupSingleToolCall = useProjectedTimeline)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        visibleSteps.forEachIndexed { idx, step ->
            key(step.key) {
                val position = when {
                    isCollapsed -> GroupPosition.None
                    visibleSteps.size == 1 -> GroupPosition.None
                    idx == 0 -> GroupPosition.First
                    idx == visibleSteps.lastIndex -> GroupPosition.Last
                    else -> GroupPosition.Middle
                }
                val drawLineAbove = idx > 0
                val drawLineBelow = idx < visibleSteps.lastIndex
                when (step) {
                    is RunTimelineStep.Message -> RunMessageStepRow(
                        message = step.message,
                        position = position,
                        runIdentityColor = runIdentityColor,
                        drawLineAbove = drawLineAbove,
                        drawLineBelow = drawLineBelow,
                        renderRow = renderRow,
                    )

                    is RunTimelineStep.ToolCallGroup -> RunToolCallGroupStepRow(
                        step = step,
                        runIdentityColor = runIdentityColor,
                        drawLineAbove = drawLineAbove,
                        drawLineBelow = drawLineBelow,
                        animateRows = isStreaming,
                        activeApprovalRequestId = activeApprovalRequestId,
                        onApprovalDecision = onApprovalDecision,
                    )
                }
            }
        }
    }
}

internal sealed interface RunTimelineStep {
    val key: String

    data class Message(
        val message: UiMessage,
    ) : RunTimelineStep {
        override val key: String = message.id
    }

    data class ToolCallGroup(
        val messages: List<UiMessage>,
        val toolCalls: List<UiToolCall>,
        val pendingApprovalToolCallIds: Set<String>,
        val approvalRequests: List<UiApprovalRequest>,
    ) : RunTimelineStep {
        override val key: String = "tool-group-${messages.first().id}"
    }
}

/**
 * [groupSingleToolCall] lets the projected timeline (letta-mobile-8kdjm.7) render a LONE
 * tool call through the same component family as a multi-call group. Legacy leaves it
 * false so a single call stays a plain message row exactly as before.
 */
internal fun compactRunToolCallSteps(
    messages: List<UiMessage>,
    groupSingleToolCall: Boolean = false,
): List<RunTimelineStep> {
    if (messages.isEmpty()) return emptyList()
    val steps = ArrayList<RunTimelineStep>(messages.size)
    val pendingToolMessages = ArrayList<UiMessage>()

    fun flushToolMessages() {
        when (pendingToolMessages.size) {
            0 -> Unit
            1 -> if (!groupSingleToolCall) {
                steps.add(RunTimelineStep.Message(pendingToolMessages.single()))
            } else {
                val single = pendingToolMessages.single()
                steps.add(
                    RunTimelineStep.ToolCallGroup(
                        messages = listOf(single),
                        toolCalls = single.toolCalls.orEmpty(),
                        pendingApprovalToolCallIds = single.approvalRequest?.toolCalls
                            .orEmpty()
                            .mapTo(mutableSetOf()) { it.toolCallId },
                        approvalRequests = listOfNotNull(single.approvalRequest),
                    )
                )
            }
            else -> {
                val groupedMessages = pendingToolMessages.toList()
                steps.add(
                    RunTimelineStep.ToolCallGroup(
                        messages = groupedMessages,
                        toolCalls = groupedMessages.flatMap { it.toolCalls.orEmpty() },
                        pendingApprovalToolCallIds = groupedMessages
                            .flatMap { message -> message.approvalRequest?.toolCalls.orEmpty() }
                            .mapTo(mutableSetOf()) { it.toolCallId },
                        approvalRequests = groupedMessages
                            .mapNotNull { it.approvalRequest }
                            .distinctBy { it.requestId },
                    )
                )
            }
        }
        pendingToolMessages.clear()
    }

    messages.forEach { message ->
        when {
            message.isRunCompactableToolCallMessage() -> {
                pendingToolMessages += message
            }
            message.hasStandaloneContentAndToolCalls() -> {
                flushToolMessages()
                steps.add(RunTimelineStep.Message(message.withoutToolCallsForStandaloneContent()))
                pendingToolMessages += message.withoutStandaloneContentForToolGroup()
            }
            else -> {
                flushToolMessages()
                steps.add(RunTimelineStep.Message(message))
            }
        }
    }
    flushToolMessages()
    return steps
}

private fun UiMessage.isRunCompactableToolCallMessage(): Boolean =
    role == "assistant" &&
        !isReasoning &&
        !isError &&
        content.isBlank() &&
        generatedUi == null &&
        approvalResponse == null &&
        attachments.isEmpty() &&
        !toolCalls.isNullOrEmpty()

private fun UiMessage.hasStandaloneContentAndToolCalls(): Boolean =
    role == "assistant" &&
        !isReasoning &&
        !isError &&
        content.isNotBlank() &&
        generatedUi == null &&
        approvalResponse == null &&
        attachments.isEmpty() &&
        !toolCalls.isNullOrEmpty()

private fun UiMessage.withoutToolCallsForStandaloneContent(): UiMessage =
    copy(toolCalls = null, approvalRequest = null)

private fun UiMessage.withoutStandaloneContentForToolGroup(): UiMessage =
    copy(content = "")

/**
 * When collapsed, picks the most representative message to show as preview.
 * Skips reasoning bubbles so the user sees tool call output or assistant text
 * rather than hidden chain-of-thought. Falls back to [messages.last] if every
 * message is reasoning or the list only contains one entry.
 */
private fun selectCollapsedPreview(messages: List<UiMessage>): UiMessage {
    // Walk backwards from newest â€” the first non-reasoning hit is the
    // most relevant preview of what the run actually *did*.
    for (i in messages.lastIndex downTo 0) {
        if (!messages[i].isReasoning) return messages[i]
    }
    return messages.last()
}

/**
 * One step row: gutter on the left (dot + connector segments) and the
 * caller-supplied bubble on the right.
 */
@Composable
private fun RunMessageStepRow(
    message: UiMessage,
    position: GroupPosition,
    runIdentityColor: androidx.compose.ui.graphics.Color,
    drawLineAbove: Boolean,
    drawLineBelow: Boolean,
    renderRow: @Composable (
        message: UiMessage,
        position: GroupPosition,
        rowModifier: Modifier,
    ) -> Unit,
) {
    val dotColor = message.runStepDotColor()
    val icon = remember(message.id, message.role, message.isReasoning, message.toolCalls, message.approvalRequest) {
        message.runStepDotIcon()
    }
    RunStepRow(
        stepKey = message.id,
        dotColor = dotColor,
        stepDotCenterY = message.runStepDotCenterY(),
        runIdentityColor = runIdentityColor,
        drawLineAbove = drawLineAbove,
        drawLineBelow = drawLineBelow,
    ) { rowModifier ->
        // Touch the icon classification value so the IDE/compiler sees the
        // dependency chain (and so a future visual upgrade can swap the dot
        // for an actual icon trivially).
        @Suppress("UNUSED_EXPRESSION") icon
        renderRow(message, position, rowModifier.padding(start = 6.dp))
    }
}

@Composable
private fun RunToolCallGroupStepRow(
    step: RunTimelineStep.ToolCallGroup,
    runIdentityColor: androidx.compose.ui.graphics.Color,
    drawLineAbove: Boolean,
    drawLineBelow: Boolean,
    animateRows: Boolean,
    activeApprovalRequestId: String?,
    onApprovalDecision: ((String, List<String>, Boolean, String?) -> Unit)?,
) {
    if (LocalUseProjectedToolTimeline.current) {
        ProjectedToolTimelineGroupStepRow(
            step = step,
            runIdentityColor = runIdentityColor,
            drawLineAbove = drawLineAbove,
            drawLineBelow = drawLineBelow,
            animateRows = animateRows,
            activeApprovalRequestId = activeApprovalRequestId,
            onApprovalDecision = onApprovalDecision,
        )
        return
    }

    val dotColor = if (step.pendingApprovalToolCallIds.isNotEmpty()) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.primary
    }
    RunStepRow(
        stepKey = step.key,
        dotColor = dotColor,
        stepDotCenterY = CompactToolCallGroupStepDotCenterY,
        runIdentityColor = runIdentityColor,
        drawLineAbove = drawLineAbove,
        drawLineBelow = drawLineBelow,
    ) { rowModifier ->
        CompactToolCallGroupCard(
            toolCalls = step.toolCalls,
            pendingApprovalToolCallIds = step.pendingApprovalToolCallIds,
            modifier = rowModifier.padding(start = 6.dp),
            approvalRequests = step.approvalRequests,
            activeApprovalRequestId = activeApprovalRequestId,
            onApprovalDecision = onApprovalDecision,
            animateRows = animateRows,
            rowAnimationKeyPrefix = "run|${step.key}",
        )
    }
}

@Composable
internal fun RunStepRow(
    stepKey: String,
    dotColor: androidx.compose.ui.graphics.Color,
    stepDotCenterY: androidx.compose.ui.unit.Dp,
    runIdentityColor: androidx.compose.ui.graphics.Color,
    drawLineAbove: Boolean,
    drawLineBelow: Boolean,
    content: @Composable (Modifier) -> Unit,
) {
    val stepDotTopPadding = stepDotCenterY - (StepDotSize / 2f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawWithContent {
                drawContent()

                val cx = RunGutterWidth.toPx() / 2f
                val dotCenterY = stepDotCenterY.toPx()
                val stroke = RunIdentityLineWidth.toPx()
                val dotPattern = PathEffect.dashPathEffect(
                    floatArrayOf(RunIdentityDotLength.toPx(), RunIdentityDotGap.toPx()),
                )
                if (drawLineAbove) {
                    drawLine(
                        color = runIdentityColor,
                        start = Offset(cx, 0f),
                        end = Offset(cx, dotCenterY),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                        pathEffect = dotPattern,
                    )
                }
                if (drawLineBelow) {
                    drawLine(
                        color = runIdentityColor,
                        start = Offset(cx, dotCenterY),
                        end = Offset(cx, size.height),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                        pathEffect = dotPattern,
                    )
                }
            },
        verticalAlignment = Alignment.Top,
    ) {
        // Gutter column: a fixed-width box that draws the connector lines
        // and the dot. We keep this layout-stable so successive rows align
        // pixel-perfect (letta-mobile-m772.9: dots centred on the gutter axis,
        // lines on the same axis so there's no horizontal jitter).
        Box(
            modifier = Modifier
                .width(RunGutterWidth),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(modifier = Modifier.height(stepDotTopPadding))
                Box(
                    modifier = Modifier
                        .size(StepDotSize)
                        .testTag(RunBlockTestTags.dot(stepKey))
                        .background(dotColor, CircleShape),
                )
            }
        }

        // Right-hand bubble. Caller decides padding inside the row; we just
        // hand them a Modifier that fills the remaining width.
        content(Modifier.fillMaxWidth())
    }
}

private fun UiMessage.runStepDotCenterY() = when {
    !toolCalls.isNullOrEmpty() -> ToolCallStepDotCenterY
    else -> DefaultStepDotCenterY
}

// region Previews

private data class PreviewRunMessageSpec(
    val id: String,
    val content: String,
    val runId: String = "preview-run",
    val stepId: String? = "step-$id",
    val latencyMs: Long? = null,
)

private data class PreviewRunMessages(
    val stepContents: List<String>,
) {
    fun toUiMessages(): List<UiMessage> = stepContents.mapIndexed { index, content ->
        previewRunMessage(PreviewRunMessageSpec(id = "step-${index + 1}", content = content))
    }
}

private fun previewRunMessage(spec: PreviewRunMessageSpec): UiMessage = UiMessage(
    id = spec.id,
    role = "assistant",
    content = spec.content,
    timestamp = "2026-08-08T00:00:00Z",
    runId = spec.runId,
    stepId = spec.stepId,
    latencyMs = spec.latencyMs,
)

@Composable
private fun previewRunBubble(message: UiMessage, position: GroupPosition, rowModifier: Modifier) {
    // Bubble geometry mirrors `MessageBubbleSurface` enough to keep the
    // timeline dot anchored on the first text baseline
    // (DefaultStepDotCenterY = 17.dp). Anything heavier than the token's
    // bubblePaddingVertical pushes the text below the dot.
    //
    // Single source of truth: the design-system chat shape + dimens tokens
    // (LettaChatTokens.shapes.bubbleRadiusDp / dimens.bubblePaddingHorizontalDp /
    // bubblePaddingVerticalDp). If the design system tightens or loosens the
    // bubble, this preview follows automatically — no second copy of the
    // numbers to drift.
    val bubbleRadius = MaterialTheme.chatShapes.bubbleRadius
    val bubblePaddingHorizontal = MaterialTheme.chatDimens.bubblePaddingHorizontal
    val bubblePaddingVertical = MaterialTheme.chatDimens.bubblePaddingVertical
    androidx.compose.material3.Surface(
        modifier = rowModifier.padding(vertical = bubblePaddingVertical),
        color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLow,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(bubbleRadius),
    ) {
        androidx.compose.material3.Text(
            text = message.content,
            modifier = androidx.compose.ui.Modifier.padding(horizontal = bubblePaddingHorizontal),
            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * Preview wrapper that delegates straight to [RunBlock].
 *
 * Preview spacing note (letta-mobile handoff, RunBlock preview tightening):
 * the runtime text-to-text gap between `RunActivityDisclosure`'s "Worked"
 * title and the first step's first baseline is ~22-23dp (driven by the
 * disclosure's own verticalPadding + minHeight). An earlier attempt tried
 * to tighten the preview by passing `modifier = Modifier.offset(y = (-5).dp)`
 * to `RunBlock`, but `RunActivityDisclosure` and the steps `Box` are
 * siblings inside the same `Column`, so a single offset shifts them
 * together and the internal gap is unchanged — only the top edge moved
 * (and clipped the frame).
 *
 */
/**
 * Slim preview-only wrapper that renders the [RunActivityDisclosure] header
 * and the per-step rows directly so the gap between them can be tightened
 * independently of the runtime layout. Used by [RunBlockExpandedPreview] as
 * a single-preview rollout of the tightened spacing; the broader preview
 * set still goes through [PreviewRunBlock] (which mirrors runtime
 * geometry exactly) until this is approved.
 *
 * Reuses the shared [RunBlockStepsColumn] helper that production
 * [RunBlock] uses for its per-step rendering, so there's no step-row
 * duplication between production and the slim preview.
 */
@Composable
private fun PreviewRunBlockSlim(spec: PreviewRunBlockSpec) {
    LettaPreviewFrame {
        LettaChatTheme {
            val uiMessages = spec.messages.toUiMessages()
            val activity = projectRunActivity(uiMessages, spec.isStreaming)
                ?: return@LettaChatTheme
            val collapsible = uiMessages.size > 1
            // Single Column drives both the disclosure header and the
            // steps body below it; the timeline gutter is painted by the
            // step rows themselves (mirrors production RunBlock's outer
            // Column shape).
            Column(modifier = Modifier.fillMaxWidth()) {
                RunActivityDisclosure(
                    activity = activity,
                    collapsed = !spec.expanded,
                    onToggleCollapsed = {},
                    collapsible = collapsible,
                    // Preview-only: route through "simple" mode so the
                    // disclosure shrinks its own minHeight (48dp -> 36dp)
                    // and verticalPadding (6dp -> 4dp), which together
                    // collapses the text-to-text gap well below the
                    // runtime ~22dp without touching production layout.
                    chatMode = "simple",
                )
                // Preview-only: tighter than the runtime layout (~22dp gap
                // driven by RunActivityDisclosure's verticalPadding + minHeight).
                // Target ~8dp text-to-text.
                Spacer(modifier = Modifier.height(8.dp))
                // Preview-only: offset the steps column up by 8dp so the
                // step bubble's design-system top padding (chatDimens
                // bubblePaddingVertical) doesn't double up with our spacer
                // and create a visible gap that's looser than the runtime
                // layout this preview is supposed to mirror tightly.
                Box(modifier = Modifier.offset(y = (-8).dp)) {
                    RunBlockStepsColumn(
                        messages = uiMessages,
                        isCollapsed = !spec.expanded,
                        useProjectedTimeline = LocalUseProjectedToolTimeline.current,
                        runIdentityColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.24f),
                        isStreaming = spec.isStreaming,
                        activeApprovalRequestId = null,
                        onApprovalDecision = null,
                        renderRow = ::previewRunBubble,
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewRunBlock(spec: PreviewRunBlockSpec) {
    LettaPreviewFrame {
        LettaChatTheme {
            RunBlock(
                messages = spec.messages.toUiMessages(),
                collapsed = !spec.expanded,
                onToggleCollapsed = {},
                isStreaming = spec.isStreaming,
                renderRow = ::previewRunBubble,
            )
        }
    }
}

private data class PreviewRunBlockSpec(
    val messages: PreviewRunMessages,
    val expanded: Boolean = true,
    val isStreaming: Boolean = false,
)

private val previewRunBlockThreeStepMessages = PreviewRunMessages(
    stepContents = listOf(
        "I will search the codebase for matching patterns.",
        "Found three candidates, let me check each.",
        "All three confirmed, here is the summary.",
    ),
)

@PreviewLightDark
@Composable
private fun RunBlockExpandedPreview() {
    // Rollout target for the tightened preview spacing. Collapsed + Working
    // previews still go through PreviewRunBlock until this is approved.
    PreviewRunBlockSlim(
        PreviewRunBlockSpec(
            messages = previewRunBlockThreeStepMessages,
            expanded = true,
        ),
    )
}

@PreviewLightDark
@Composable
private fun RunBlockCollapsedPreview() {
    // Mirrors the tightened spacing rollout used by RunBlockExpandedPreview:
    // routes through PreviewRunBlockSlim so the gap between the
    // RunActivityDisclosure "Worked" title and the first step is the
    // preview-tuned ~8dp instead of the runtime ~22dp.
    PreviewRunBlockSlim(
        PreviewRunBlockSpec(
            messages = previewRunBlockThreeStepMessages,
            expanded = false,
        ),
    )
}

@PreviewLightDark
@Composable
private fun RunBlockWorkingPreview() {
    PreviewRunBlock(
        PreviewRunBlockSpec(
            messages = PreviewRunMessages(
                stepContents = listOf("Starting the diagnostic sweep…"),
            ),
            expanded = true,
            isStreaming = true,
        ),
    )
}

// endregion
