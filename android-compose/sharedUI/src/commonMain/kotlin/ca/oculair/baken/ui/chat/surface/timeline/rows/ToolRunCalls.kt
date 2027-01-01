package ca.oculair.baken.ui.chat.surface.timeline.rows

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import ca.oculair.baken.data.model.UiApprovalRequest
import ca.oculair.baken.data.model.UiToolCall
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import kotlin.time.Clock

/**
 * A message's (or a run's) tool calls and the approval requests among them: what [RunToolSteps]
 * lists as step lines, in a run or on its own.
 */
@Immutable
internal data class ToolRunCalls(
    val toolCalls: ImmutableList<UiToolCall>,
    val approvals: ImmutableList<UiApprovalRequest> = persistentListOf(),
)

/** The request (if any) that carries [call]. */
internal fun List<UiApprovalRequest>.requestFor(call: UiToolCall): UiApprovalRequest? =
    firstOrNull { request -> request.toolCalls.any { it.toolCallId == call.toolCallId } }

/** Seconds since [startedAtEpochMs] (or since first shown), ticking once a second while [active]. */
@Composable
internal fun rememberElapsedSeconds(active: Boolean, startedAtEpochMs: Long?): State<Long> =
    produceState(0L, active, startedAtEpochMs) {
        value = elapsedSecondsSince(startedAtEpochMs) ?: 0L
        while (active) {
            delay(ELAPSED_TICK_MILLIS)
            value = elapsedSecondsSince(startedAtEpochMs) ?: (value + 1L)
        }
    }

private fun elapsedSecondsSince(startedAtEpochMs: Long?): Long? =
    startedAtEpochMs?.let { ((Clock.System.now().toEpochMilliseconds() - it).coerceAtLeast(0L)) / ELAPSED_TICK_MILLIS }

private const val ELAPSED_TICK_MILLIS = 1_000L
