package ca.oculair.baken.ui.chat.surface.timeline

import ca.oculair.baken.ui.chat.surface.timeline.days.DayLabel
import ca.oculair.baken.ui.chat.surface.timeline.days.dayLabelOf
import androidx.compose.foundation.shape.CircleShape
import ca.oculair.baken.ui.chat.surface.timeline.rows.TimelineArrow
import ca.oculair.baken.ui.components.line.ArrowDirection
import ca.oculair.baken.ui.theme.ChatRowInsetShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.timeline_scroll_to_latest
import ca.oculair.baken.sharedui.resources.timeline_today
import ca.oculair.baken.sharedui.resources.timeline_yesterday
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.theme.ChatRowSpacing
import ca.oculair.baken.ui.theme.ChatTimelineDimens
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.datetime.LocalDate
import org.jetbrains.compose.resources.stringResource

/** Test tags for the timeline's chrome. */
internal object ChatTimelineTags {
    const val LIST = "chat-timeline-list"
    const val SKELETON = "chat-timeline-skeleton"
    const val STATUS = "chat-timeline-status"
    const val WELCOME = "chat-timeline-welcome"
    const val EMPTY = "chat-timeline-empty"
    const val WAITING = "chat-timeline-waiting"
    const val SCROLL_TO_LATEST = "chat-timeline-scroll-to-latest"
    const val THINKING = "chat-timeline-thinking"
    const val PINNED_PROMPT = "chat-timeline-pinned-prompt"
    const val A2UI_STACK = "chat-timeline-a2ui"
    const val GOAL = "chat-timeline-goal"
    const val FONT_SCALE = "chat-timeline-font-scale"
}

/** Animated strengths for the two viewport edges. */
@Stable
internal class TimelineFadeAlphas(top: State<Float>, bottom: State<Float>) {
    constructor(top: Float, bottom: Float) : this(mutableStateOf(top), mutableStateOf(bottom))

    val top by top
    val bottom by bottom
    /** Some band draws: the mask is skipped altogether when none does. */
    val anyShown by derivedStateOf { this.top > 0f || this.bottom > 0f }
}

/**
 * Edge fades for a REVERSED list: "can scroll forward" is toward older rows (the top) and "can
 * scroll backward" toward the newest (the bottom). The prompt floats over the list without moving either edge.
 */
@Composable
internal fun rememberTimelineFadeAlphas(
    canScrollTowardOlder: Boolean,
    canScrollTowardNewer: Boolean,
): TimelineFadeAlphas {
    val top = animateFloatAsState(
        targetValue = if (canScrollTowardOlder) 1f else 0f,
        animationSpec = tween(ChatTimelineDimens.fadeAnimationMillis),
        label = "timelineTopFade",
    )
    val bottom = animateFloatAsState(
        targetValue = if (canScrollTowardNewer) 1f else 0f,
        animationSpec = tween(ChatTimelineDimens.fadeAnimationMillis),
        label = "timelineBottomFade",
    )
    return remember(top, bottom) { TimelineFadeAlphas(top, bottom) }
}

/**
 * Dissolves the top and bottom of the content to transparent with a DstIn gradient mask, so the
 * list grades into the surrounding chrome instead of hard-clipping. Lifted from desktop's
 * fadingEdges (Android's chatFadingEdges is the same idea). No-op when every alpha is 0.
 *
 * [sticky] protects the next prompt as it rides up toward the header.
 * Short docked bubbles extend the chrome cover; taller ones tint the passing reply.
 */
internal fun Modifier.timelineFadingEdges(
    alphas: TimelineFadeAlphas,
    topLength: Dp = ChatTimelineDimens.topFadeLength,
    bottomLength: Dp = ChatTimelineDimens.bottomFadeLength,
    sticky: PinnedPrompt? = null,
    chrome: Dp = 0.dp,
): Modifier {
    // Keep the glide and lazy row layers attached across first overflow; isolate only active masks.
    return this
        .graphicsLayer {
            compositingStrategy = if (alphas.anyShown) CompositingStrategy.Offscreen else CompositingStrategy.Auto
        }
        .drawWithContent {
            drawContent()
            if (!alphas.anyShown) return@drawWithContent
            val guard = sticky?.ridingPromptTopPx?.toFloat() ?: Float.MAX_VALUE
            val grade = ChatTimelineDimens.coveredEdgeGradeLength.toPx()
            // Under floating chrome the rows clear behind it and are back in just below it.
            if (chrome > 0.dp) {
                drawTopBand(chrome.toPx(), grade, alphas.top, guard)
            } else {
                drawFadeBand(minOf(topLength.toPx(), guard), alphas.top, fromTop = true)
            }
            // Extend the cover across compact prompts. Beside tall prompts keep replies readable.
            if (sticky != null) {
                withPinnedCoverBand(sticky.measuredCopyHeightPx, sticky.tintBottomPx, guard, grade) { edge, strength ->
                    drawTopBand(edge, grade, alphas.top * strength, guard)
                }
            }
            drawFadeBand(bottomLength.toPx(), alphas.bottom, fromTop = false)
        }
}

/** Push-out clips the drawn band, not the measured bubble used to choose its opacity. */
internal inline fun <T> withPinnedCoverBand(
    heightPx: Int, bottomPx: Int, guardPx: Float, gradePx: Float, band: (Float, Float) -> T,
): T {
    val bottom = minOf(bottomPx.toFloat(), guardPx)
    return if (heightPx <= COMPACT_COVER_GRADES * gradePx) {
        band(bottom, 1f)
    } else {
        band(bottom - gradePx, PINNED_TINT)
    }
}

private const val COMPACT_COVER_GRADES = 4
private const val PINNED_TINT = 0.45f

/**
 * Dims the content down to [edgePx] at [alpha]'s strength, then grades it back in over [lengthPx],
 * never past [guardPx] (a prompt riding up under it is not shaded).
 */
private fun DrawScope.drawTopBand(edgePx: Float, lengthPx: Float, alpha: Float, guardPx: Float) {
    if (alpha <= 0f || edgePx <= 0f) return
    val end = minOf(edgePx + lengthPx, size.height, maxOf(guardPx, edgePx))
    if (end <= 0f) return
    val faded = Color.Black.copy(alpha = 1f - alpha)
    val solidUntil = (edgePx / end).coerceIn(0f, 1f)
    drawRect(
        brush = Brush.verticalGradient(
            0f to faded,
            solidUntil to faded,
            1f to Color.Black,
            startY = 0f,
            endY = end,
        ),
        size = Size(size.width, end),
        blendMode = BlendMode.DstIn,
    )
}

private fun DrawScope.drawFadeBand(lengthPx: Float, alpha: Float, fromTop: Boolean) {
    val band = lengthPx.coerceAtMost(size.height / 2f)
    if (alpha <= 0f || band <= 0f) return
    val startY = if (fromTop) 0f else size.height - band
    val faded = Color.Black.copy(alpha = 1f - alpha)
    drawRect(
        brush = Brush.verticalGradient(
            colors = if (fromTop) listOf(faded, Color.Black) else listOf(Color.Black, faded),
            startY = startY,
            endY = startY + band,
        ),
        topLeft = Offset(0f, startY),
        size = Size(size.width, band),
        blendMode = BlendMode.DstIn,
    )
}

/** A quiet squircle, not a FAB: it sits over the reading area (desktop ScrollToLatestButton). */
@Composable
internal fun ScrollToLatestButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier.size(LettaDimens.Control.iconButton).testTag(ChatTimelineTags.SCROLL_TO_LATEST),
        shape = ChatRowInsetShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(LettaDimens.Stroke.hairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Box(contentAlignment = Alignment.Center) {
            TimelineArrow(ArrowDirection.Down, stringResource(Res.string.timeline_scroll_to_latest), size = LettaDimens.Control.icon)
        }
    }
}

/**
 * Trails the thread while the agent is working and nothing has streamed yet: the Android
 * thinking token (designsystem ThinkingTextToken as ChatScreen feeds it), "0:12  Thinking…" or
 * "0:12  Running Bash", its glyphs swept by a primary/tertiary gradient.
 */
@Composable
internal fun ThinkingRow(messages: List<UiMessage>, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .widthIn(max = ChatColumnMaxWidth)
            .fillMaxWidth()
            .heightIn(min = ChatRowSpacing.thinkingRowHeight)
            .padding(vertical = LettaDimens.Space.xs)
            .testTag(ChatTimelineTags.THINKING),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThinkingStatusText(messages)
    }
}

/** A day boundary as the Android timeline marks it (designsystem DateSeparator): a small centred pill. */
@Composable
internal fun DayDividerRow(date: LocalDate, today: LocalDate, modifier: Modifier = Modifier) {
    val label = when (val day = dayLabelOf(date, today)) {
        DayLabel.Today -> stringResource(Res.string.timeline_today)
        DayLabel.Yesterday -> stringResource(Res.string.timeline_yesterday)
        is DayLabel.Date -> day.text
    }
    Box(
        modifier = modifier.widthIn(max = ChatColumnMaxWidth).fillMaxWidth().padding(vertical = LettaDimens.Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = CircleShape) {
            Text(
                text = label,
                modifier = Modifier.padding(horizontal = LettaDimens.Space.sm, vertical = LettaDimens.Space.hair),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

