package ca.oculair.baken.ui.chat.surface.timeline

import ca.oculair.baken.ui.theme.probeDraw
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import ca.oculair.baken.data.chat.projection.parseTimestampEpochMillis
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.run_status_approval
import ca.oculair.baken.sharedui.resources.timeline_running_tool
import ca.oculair.baken.sharedui.resources.timeline_thinking
import ca.oculair.baken.sharedui.resources.timeline_thinking_elapsed
import ca.oculair.baken.ui.chat.surface.timeline.rows.formatElapsedClock
import ca.oculair.baken.ui.chat.surface.timeline.rows.hasWaitingApproval
import ca.oculair.baken.ui.chat.surface.timeline.rows.rememberElapsedSeconds
import ca.oculair.baken.ui.a11y.politeLiveRegion
import ca.oculair.baken.ui.theme.ChatRowAlpha
import ca.oculair.baken.ui.theme.ChatRowSpacing
import ca.oculair.baken.ui.theme.ChatTimelineDimens
import ca.oculair.baken.ui.theme.decorationMoves
import org.jetbrains.compose.resources.stringResource

/**
 * What the newest run is doing right now — the same strings the
 * timeline thinking row, the Touch companion, and the canvas head popup share
 * ("0:12 Thinking…" / "0:12 Running Bash").
 */
internal data class ActiveRunActivity(
    val runningToolName: String?,
    val startedAtEpochMs: Long?,
    /** A request of the run waits on the person: the token says so, not "Thinking…". */
    val awaitingApproval: Boolean = false,
)

internal fun activeRunActivity(messages: List<UiMessage>): ActiveRunActivity {
    val newestRunId = messages.lastOrNull()?.runId
    val run = messages.takeLastWhile { it.runId != null && it.runId == newestRunId }
    return ActiveRunActivity(
        runningToolName = run.flatMap { it.toolCalls.orEmpty() }
            .lastOrNull { it.status.isNullOrBlank() || it.status.equals(RUNNING_STATUS, ignoreCase = true) }
            ?.name,
        startedAtEpochMs = run.firstNotNullOfOrNull { parseTimestampEpochMillis(it.timestamp) },
        awaitingApproval = run.hasWaitingApproval(),
    )
}

private const val RUNNING_STATUS = "running"

/**
 * The thinking token's glyphs, swept by a primary/tertiary gradient. Callers own the row chrome
 * (timeline vs companion).
 */
@Composable
internal fun ThinkingStatusText(
    messages: List<UiMessage>,
    modifier: Modifier = Modifier,
    delayMessage: String? = null,
) {
    val activity = remember(messages) { activeRunActivity(messages) }
    val elapsed by rememberElapsedSeconds(active = true, startedAtEpochMs = activity.startedAtEpochMs)
    val phase = stringResource(Res.string.run_status_approval).takeIf { activity.awaitingApproval }
        ?: activity.runningToolName?.let { stringResource(Res.string.timeline_running_tool, it) }
        ?: delayMessage?.takeIf { it.isNotBlank() }
        ?: stringResource(Res.string.timeline_thinking)
    val sweep = rememberThinkingSweep()
    val scheme = MaterialTheme.colorScheme
    Text(
        text = stringResource(Res.string.timeline_thinking_elapsed, formatElapsedClock(elapsed), phase),
        style = MaterialTheme.typography.bodyMedium,
        color = scheme.onSurface,
        modifier = modifier.probeDraw("thinking")
            .defaultMinSize(minHeight = ChatRowSpacing.thinkingTextMinHeight)
            .politeLiveRegion()
            .thinkingSweep(scheme, sweep),
    )
}

@Composable
internal fun rememberThinkingSweep(): (() -> Float)? {
    val elapsed = remember { mutableLongStateOf(0L) }
    if (!decorationMoves()) return null
    LaunchedEffect(Unit) {
        // Marked as endless, as an infinite transition is: a test clock that runs by itself does not wait for it.
        var previous = withInfiniteAnimationFrameMillis { it }
        while (true) {
            withInfiniteAnimationFrameMillis { now ->
                elapsed.longValue = (elapsed.longValue + now - previous) % THINKING_SWEEP_MILLIS
                previous = now
            }
        }
    }
    return { elapsed.longValue.toFloat() / THINKING_SWEEP_MILLIS }
}

private fun Modifier.thinkingSweep(scheme: ColorScheme, phase: (() -> Float)?): Modifier = if (phase == null) this else this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val band = ChatTimelineDimens.thinkingSweepBand.toPx()
        val tail = scheme.onSurfaceVariant.copy(alpha = ChatRowAlpha.thinkingTail)
        val stops = arrayOf(
            0f to tail,
            THINKING_STOP_INNER to scheme.primary,
            THINKING_STOP_MID to scheme.tertiary,
            THINKING_STOP_OUTER to scheme.primary,
            1f to tail,
        )
        onDrawWithContent {
            drawContent()
            val startX = -band + phase() * band * THINKING_SWEEP_TRAVEL_BANDS
            drawRect(
                brush = Brush.linearGradient(colorStops = stops, start = Offset(startX, 0f), end = Offset(startX + band, 0f)),
                blendMode = BlendMode.SrcIn,
            )
        }
    }

private const val THINKING_SWEEP_MILLIS = 2_400
private const val THINKING_SWEEP_TRAVEL_BANDS = 3f
private const val THINKING_STOP_INNER = 0.35f
private const val THINKING_STOP_MID = 0.5f
private const val THINKING_STOP_OUTER = 0.65f
