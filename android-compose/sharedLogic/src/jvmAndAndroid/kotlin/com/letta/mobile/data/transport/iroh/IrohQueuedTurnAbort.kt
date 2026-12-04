package com.letta.mobile.data.transport.iroh

import com.letta.mobile.util.attr
import com.letta.mobile.data.runtime.AppServerTurnEngine
import com.letta.mobile.data.runtime.TurnRuntimeKey
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.transport.api.TurnStopOutcome
import com.letta.mobile.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * The keyed abort behind a user Stop of [turn], and only [turn]; its outcome is ready within
 * [deadlineMs] of the call.
 *
 * Skipped while [turn]'s input still waits in the App Server queue: such a turn has no run of its
 * own, so an `abort_message` would stop the turn ahead of it (another viewer's) and pause the queue.
 * The cancel's synthetic terminal still ends the turn, and ending its job releases the lease, which
 * takes the input off the server queue.
 *
 * A turn whose real run id has not streamed yet is never aborted with a null run id (the server would
 * then abort whatever run the conversation is running, possibly another turn's). The abort waits for
 * [turn]'s own run id, up to [deadlineMs]; past that, or once the turn ends, nothing is sent.
 *
 * An abort that did go out keeps waiting for its answer in [scope] after the deadline, so the
 * engine's post-abort queue hygiene still runs; only the reported outcome is bounded.
 */
internal suspend fun abortTurnWithin(
    turn: IrohActiveTurn,
    deadlineMs: Long,
    scope: CoroutineScope,
    engine: suspend () -> AppServerTurnEngine?,
): TurnStopOutcome {
    val abort = scope.async { abortOwnRun(turn, deadlineMs, engine) }
    return withTimeoutOrNull(deadlineMs.milliseconds) { abort.await() }
        ?: TurnStopOutcome.NotStopped(
            if (turn.runId.isIrohSyntheticRunId()) TurnStopOutcome.NO_RUN_ID else TurnStopOutcome.UNANSWERED,
        )
}

private suspend fun abortOwnRun(
    turn: IrohActiveTurn,
    deadlineMs: Long,
    engine: suspend () -> AppServerTurnEngine?,
): TurnStopOutcome = try {
    // Finding the run to abort is bounded by the deadline; sending the abort, once found, is not.
    var target: Pair<AppServerTurnEngine, IrohRunId>? = null
    val settled = withTimeoutOrNull(deadlineMs.milliseconds) {
        val current = engine() ?: return@withTimeoutOrNull TurnStopOutcome.NotStopped(TurnStopOutcome.ABORT_FAILED)
        if (current.isQueued(TurnRuntimeKey(turn.agentId, turn.conversationId))) {
            Telemetry.event("IrohTransport", "cancel.queued_turn", "conversationId" attr turn.conversationId, "turnId" attr turn.turnId)
            return@withTimeoutOrNull TurnStopOutcome.Withdrawn
        }
        val runId = turn.awaitServerRunIdOrEnd()
            ?: return@withTimeoutOrNull TurnStopOutcome.NotStopped(TurnStopOutcome.TURN_ENDED)
        target = current to runId
        null
    }
    target?.let { (current, runId) -> current.abortRun(turn, runId) }
        ?: settled
        ?: TurnStopOutcome.NotStopped(TurnStopOutcome.NO_RUN_ID)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
    TurnStopOutcome.NotStopped(TurnStopOutcome.ABORT_FAILED, failure.message ?: failure.toString())
}

private suspend fun AppServerTurnEngine.abortRun(turn: IrohActiveTurn, runId: IrohRunId): TurnStopOutcome {
    val response = abort(agentId = turn.agentId, conversationId = turn.conversationId, runId = runId.value)
    return when {
        response.success && response.aborted -> TurnStopOutcome.Stopped
        response.success -> TurnStopOutcome.NotStopped(TurnStopOutcome.NOT_ABORTED)
        else -> TurnStopOutcome.NotStopped(TurnStopOutcome.REFUSED, response.error)
    }
}

/**
 * Frames of a stopped turn that still reach the client: its lifecycle (start, queue, stop reason,
 * usage, error, terminal). Its content (messages, tool calls and returns, live status) does not.
 */
internal fun ServerFrame.isTurnLifecycle(): Boolean = when (this) {
    is ServerFrame.TurnStarted,
    is ServerFrame.TurnQueued,
    is ServerFrame.StopReason,
    is ServerFrame.UsageStatistics,
    is ServerFrame.Error,
    is ServerFrame.TurnDone,
    -> true
    else -> false
}
