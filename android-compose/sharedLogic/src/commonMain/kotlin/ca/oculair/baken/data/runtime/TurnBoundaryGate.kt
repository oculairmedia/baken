package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerStopReason
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeRunStatus
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** What the engine does with one inbound frame at the turn boundary. */
internal sealed interface TurnBoundaryDecision {
    val isAuthoritative: Boolean get() = false
    val allowsRunPromotion: Boolean get() = true

    /** Project the frame as usual; a terminal it carries goes through the settle path. */
    data object Project : TurnBoundaryDecision

    /** Project a non-terminal frame from a settled run: do not treat as evidence, do not promote run ID. */
    data object ProjectSettledRunDraft : TurnBoundaryDecision {
        override val allowsRunPromotion: Boolean get() = false
    }

    /** Project the frame; a terminal lifecycle it carries is authoritative and completes the turn now. */
    data object ProjectAuthoritative : TurnBoundaryDecision {
        override val isAuthoritative: Boolean get() = true
    }

    /** Skip the frame: it closes a turn this runtime key has already settled. */
    data class Drop(val reason: String) : TurnBoundaryDecision

    /** The server's loop went idle after this turn produced evidence: complete with [status]. */
    data class LoopIdle(val status: RuntimeRunStatus) : TurnBoundaryDecision {
        override val isAuthoritative: Boolean get() = true
    }
}

/** One inbound frame plus the lease facts the boundary decision reads. */
internal data class TurnBoundaryInput(
    val received: AppServerReceivedFrame,
    val leaseRunId: String?,
    val approvalOutstanding: Boolean,
)

/**
 * Authoritative turn boundaries for ONE runtime key, mirroring the reference
 * SDK's remote turn coordinator.
 *
 * Precedence, highest first:
 *  1. `turn_finished` (App Server 0.32+) completes the turn immediately. It is deduped by `turn_id`
 *     and ignored when it names a run other than the lease's promoted run.
 *  2. `update_loop_status` WAITING_ON_INPUT with no active runs is the completion fallback, but only
 *     after this lease has seen evidence (any stream delta), never while an approval is outstanding,
 *     never for WAITING_ON_APPROVAL (that is the approval continuation boundary), and never while
 *     the lease's latest round stopped to continue (`requires_approval`): that idle sits between
 *     approval-continuation rounds, and the next round's run follows it.
 *     After an abort request the idle still ends the turn as Cancelled.
 *  3. The terminal `stop_reason` delta with its settle window, for servers without `turn_finished`.
 *
 * Settled run ids and finished turn ids outlive a lease so a late or replayed terminal for a turn
 * that already ended cannot end the NEXT turn on the same key. A `turn_finished` that names no run
 * cannot be matched that way, so the gate also remembers whether the previous lease ended without
 * one (on its idle loop status, settle window or abort): that turn's own `turn_finished` may still
 * be in flight. The stream carries a turn's `turn_finished` before the next turn's deltas, so the
 * first run-less terminal `turn_finished` the next lease sees before any delta or running loop
 * status of its own is the previous turn's and is dropped; after either, or once one was dropped,
 * a run-less terminal ends the lease as before.
 */
internal class TurnBoundaryGate {
    private val lock = SynchronizedObject()
    private val finishedTurnIds = RecentIds<String>(RECENT_CAPACITY)
    private val settledRunIds = RecentIds<String>(RECENT_CAPACITY)

    /** Terminals already seen, by their own key: a replay keeps it, a new turn that reuses a run id does not. */
    private val seenTerminalKeys = RecentIds<String>(RECENT_CAPACITY)
    private var pendingAborts = 0
    private var leaseToken: Long? = null

    /** The current lease applied a terminal `turn_finished`; guarded by [lock]. */
    private var leaseTurnFinished = false

    /** The previous lease ended without its `turn_finished`, which may still arrive; guarded by [lock]. */
    private var previousTurnFinishedPending = false

    /** The current lease's boundary facts ([BoundaryPhase]); guarded by [lock]. */
    private val boundary = TurnStateMachine("boundary_gate", BoundaryPhase.AwaitingEvidence, ::boundaryTransition)

    /** The current lease's boundary phase (diagnostics and tests). */
    val phase: BoundaryPhase get() = synchronized(lock) { boundary.phase }

    /** Reset per-lease state when a new turn lease starts collecting. */
    fun beginLease(token: Long): Unit = synchronized(lock) {
        if (leaseToken == token) return@synchronized
        previousTurnFinishedPending = leaseToken != null && boundary.phase.evidenceSeen && !leaseTurnFinished
        leaseToken = token
        pendingAborts = 0
        leaseTurnFinished = false
        boundary.fire(BoundaryEvent.LeaseBegan)
    }

    /** An `abort_message` was sent for this key: a later idle loop status reads as Cancelled. */
    fun noteAbortRequested(): Unit = synchronized(lock) { boundary.fire(BoundaryEvent.AbortRequested) }

    /** Blocks new input while an abort has not yet been answered. */
    internal fun beginAbort(token: Long): Boolean = synchronized(lock) {
        if (leaseToken != token) return@synchronized false
        pendingAborts++
        true
    }

    /** Resolves one request without altering an intervening lease or another request. */
    internal fun finishAbort(token: Long, confirmed: Boolean): Unit = synchronized(lock) {
        if (leaseToken != token) return@synchronized
        pendingAborts--
        if (confirmed) boundary.fire(BoundaryEvent.AbortRequested)
    }

    /** Whether an abort was already requested for the current lease. */
    fun isAbortRequested(): Boolean = synchronized(lock) { pendingAborts > 0 || boundary.phase.abortRequested }

    /** The active lease settled [runId]; later terminals for it belong to no live turn. */
    fun noteSettled(runId: String?) {
        if (!runId.isNullOrBlank()) {
            synchronized(lock) {
                settledRunIds.add(runId, RunId(runId))
            }
        }
    }

    /**
     * The server bound [runId] to the current lease's own input. App Server run ids start over when
     * it restarts, so what this key remembers under that id is an earlier run's, not this one's.
     * A replay of that run's own terminal is still refused, by its key.
     */
    fun reclaimRun(run: RunId): Unit = synchronized(lock) {
        settledRunIds.forgetRun(run)
        finishedTurnIds.forgetRun(run)
    }

    fun decide(input: TurnBoundaryInput): TurnBoundaryDecision = synchronized(lock) {
        when (val frame = input.received.frame) {
            is AppServerInboundFrame.StreamDelta -> decideStreamDelta(input.received)
            is AppServerInboundFrame.TurnFinished -> decideTurnFinished(frame, input)
            is AppServerInboundFrame.UpdateLoopStatus -> decideLoopStatus(frame, input)
            else -> TurnBoundaryDecision.Project
        }
    }

    private fun decideStreamDelta(received: AppServerReceivedFrame): TurnBoundaryDecision {
        val runId = received.frameRunIdOrNull()
        if (runId != null && runId in settledRunIds) {
            if (received.lifecycleStatusFromTerminal() != null) {
                return TurnBoundaryDecision.Drop("terminal_delta_for_settled_run")
            }
            return TurnBoundaryDecision.ProjectSettledRunDraft
        }
        boundary.fire(received.boundaryEvent())
        // This lease's own delta: the previous turn's turn_finished came before it, if at all.
        previousTurnFinishedPending = false
        return TurnBoundaryDecision.Project
    }

    /** Every own delta is evidence; a stop_reason also says whether the round continues. */
    private fun AppServerReceivedFrame.boundaryEvent(): BoundaryEvent = when {
        terminalMessageTypeOrNull() != STOP_REASON -> BoundaryEvent.Delta
        stopReasonOrNull() == AppServerStopReason.REQUIRES_APPROVAL -> BoundaryEvent.RoundStoppedForApproval
        else -> BoundaryEvent.RoundStopped
    }

    /** Why [frame] repeats a terminal this key already saw; null when it is new. */
    private fun repeatReason(frame: AppServerInboundFrame.TurnFinished): String? = when {
        frame.turnId?.value in finishedTurnIds -> "duplicate_turn_id"
        frame.idempotencyKey in seenTerminalKeys -> "replayed_terminal"
        else -> null
    }

    private fun rememberTerminalKey(frame: AppServerInboundFrame.TurnFinished) {
        if (frame.idempotencyKey.isNotBlank()) seenTerminalKeys.add(frame.idempotencyKey, run = null)
    }

    private fun decideTurnFinished(
        frame: AppServerInboundFrame.TurnFinished,
        input: TurnBoundaryInput,
    ): TurnBoundaryDecision {
        val leaseRunId = input.leaseRunId
        repeatReason(frame)?.let { return TurnBoundaryDecision.Drop(it) }
        val terminal = AppServerStopReason.isTerminal(frame.stopReason)
        if (terminal) rememberTerminalKey(frame)
        val runId = frame.runId?.takeIf { it.isNotBlank() }
        if (runId != null) {
            if (runId in settledRunIds) {
                if (terminal && frame.turnId != null) finishedTurnIds.add(frame.turnId.value, RunId(runId))
                return TurnBoundaryDecision.Drop("run_already_settled")
            }
            if (leaseRunId != null && runId != leaseRunId) {
                return TurnBoundaryDecision.Drop("superseded_run")
            }
        }
        if (!terminal) return TurnBoundaryDecision.Project
        frame.turnId?.let { finishedTurnIds.add(it.value, runId?.let(::RunId)) }
        if (runId == null && previousTurnFinishedPending) {
            previousTurnFinishedPending = false
            return TurnBoundaryDecision.Drop("previous_turn_terminal")
        }
        leaseTurnFinished = true
        return TurnBoundaryDecision.ProjectAuthoritative
    }

    private fun decideLoopStatus(
        frame: AppServerInboundFrame.UpdateLoopStatus,
        input: TurnBoundaryInput,
    ): TurnBoundaryDecision {
        // A run processing for this lease started after the previous turn's turn_finished, if any.
        if (isRunning(frame)) previousTurnFinishedPending = false
        val phase = boundary.phase
        val abortRequested = pendingAborts > 0 || phase.abortRequested
        if (!phase.evidenceSeen || heldByApproval(input, abortRequested)) return TurnBoundaryDecision.Project
        if (frame.loopStatus.status != LOOP_WAITING_ON_INPUT) return TurnBoundaryDecision.Project
        if (frame.loopStatus.activeRunIds.isNotEmpty()) return TurnBoundaryDecision.Project
        // An aborted phase never continues: the round-stop fact is dropped on abort.
        if (phase.roundContinues && !abortRequested) return TurnBoundaryDecision.Project
        val status = if (abortRequested) RuntimeRunStatus.Cancelled else RuntimeRunStatus.Completed
        return TurnBoundaryDecision.LoopIdle(status)
    }

    private fun isRunning(frame: AppServerInboundFrame.UpdateLoopStatus): Boolean = when (frame.loopStatus.status) {
        LoopPhase.Indeterminate.wire -> false
        LOOP_WAITING_ON_INPUT -> frame.loopStatus.activeRunIds.isNotEmpty()
        else -> true
    }

    /**
     * A parked approval holds the turn open, unless the turn was aborted: nobody can answer it then,
     * and a server that sends no turn_finished must still be able to end the turn.
     */
    private fun heldByApproval(input: TurnBoundaryInput, abortRequested: Boolean) =
        input.approvalOutstanding && !abortRequested

    /** Insertion-ordered, bounded ids and the run each belongs to: the oldest is evicted past [capacity]. */
    private class RecentIds<T>(private val capacity: Int) {
        private val runs = LinkedHashMap<T, RunId?>()

        operator fun contains(id: T?): Boolean = id != null && runs.containsKey(id)

        fun add(id: T, run: RunId?) {
            runs.remove(id)
            runs[id] = run
            if (runs.size > capacity) runs.remove(runs.keys.first())
        }

        fun forgetRun(run: RunId) {
            runs.filterValues { it == run }.keys.forEach(runs::remove)
        }
    }

    companion object {
        const val LOOP_WAITING_ON_INPUT: String = "WAITING_ON_INPUT"
        private const val RECENT_CAPACITY = 32
        private const val STOP_REASON = "stop_reason"
    }
}
