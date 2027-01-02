package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.effect.Timer

/** collect: client-only quiet, idle and reconnect deadlines. */
internal fun Step.arm(kind: Timer, at: Long) = Step(
    state.copy(deadlines = state.deadlines + (kind to at)), effects + Effect.StartTimer(kind, at),
)

internal fun Step.cancel(kind: Timer) = if (kind !in state.deadlines) this else Step(
    state.copy(deadlines = state.deadlines - kind), effects + Effect.CancelTimer(kind),
)

internal fun Step.watch(now: Long): Step {
    if (state.outcome != null) return cancel(Timer.Idle)
    if (state.approvals.isNotEmpty() || state.policy.idleMs <= 0) return cancel(Timer.Idle)
    return arm(Timer.Idle, now + state.policy.idleMs)
}

internal fun State.disconnect(now: Long): Step = if (interruptedAt != null) Step(this)
    else Step(copy(interruptedAt = now)).arm(Timer.Reconnect, now + policy.reconnectMs)

internal fun State.reconnect(event: Event.Reconnected): Step {
    val deadline = deadlines[Timer.Reconnect] ?: return Step(this)
    return if (event.now >= deadline) finish(TurnOutcome.StreamEnded)
    else Step(copy(interruptedAt = null)).cancel(Timer.Reconnect)
}

private fun Event.TimerFired.paused(): Boolean {
    if (kind != Timer.Idle) return false
    if (approvals) return true
    return queued && !generationLost
}

internal fun State.timer(event: Event.TimerFired): Step {
    if (event.paused()) {
        return Step(this).watch(event.now)
    }
    val deadline = deadlines[event.kind] ?: return Step(this)
    if (event.now < deadline) return Step(this).arm(event.kind, deadline)
    return when (event.kind) {
        Timer.Idle -> finish(TurnOutcome.IdleTimedOut)
        Timer.Reconnect -> finish(TurnOutcome.StreamEnded)
        Timer.Quiet -> pendingTerminal?.let { terminal(it) } ?: Step(this)
    }
}

/** runTurn: reconcile only a streaming owner, and retire it only on positive death evidence. */
internal enum class BusyAction { Reject, Probe, Retire }

internal fun busyAction(phase: TurnLeasePhase, evidence: OwnerLiveness? = null): BusyAction = when {
    phase != TurnLeasePhase.Streaming -> BusyAction.Reject
    evidence == null -> BusyAction.Probe
    evidence == OwnerLiveness.Dead -> BusyAction.Retire
    else -> BusyAction.Reject
}

/** release: decide recovery before any successor may acquire this conversation. */
internal enum class OrphanAction { Abort, Unsettled, Settled }

internal fun orphanAction(facts: ReleaseEvidence): OrphanAction = when {
    !mayOutliveRelease(facts) -> OrphanAction.Settled
    facts.abortAlreadyRequested || !namesOwnRun(facts) -> OrphanAction.Unsettled
    else -> OrphanAction.Abort
}

/**
 * True when the lease's server turn may keep running after release unless an abort of it is
 * confirmed: the lease ended without a server terminal, on the live connection, with a run of
 * its own (a [TurnLeasePhase.Queued] lease has none), and not because the turn is over,
 * unreachable or owned elsewhere.
 */
private fun mayOutliveRelease(facts: ReleaseEvidence): Boolean {
    if (facts.releaseReason !in ABORTING_REASONS) return false
    if (facts.generationSuperseded || facts.phase == TurnLeasePhase.Queued) return false
    if (facts.lastTerminal != null && facts.lastTerminalSource !in LOCAL_TERMINAL_SOURCES) return false
    return !facts.handover
}

/**
 * `abort_message` without a run id aborts WHATEVER run is active on the
 * runtime, which may be another viewer's turn, and it also pauses the server queue.
 *
 *  - A lease still [TurnLeasePhase.Queued] has no run of its own: the active run belongs to
 *    the turn ahead, so it is never aborted, with or without a run id.
 *  - A cancellation that never saw this lease's run cannot name it, so it does not abort.
 */
private fun namesOwnRun(facts: ReleaseEvidence): Boolean {
    if (facts.phase == TurnLeasePhase.Queued) return false
    return facts.runId != null || facts.releaseReason !in NEEDS_OWN_RUN_REASONS
}

private val ABORTING_REASONS = setOf(
    TurnReleaseReason.WATCHDOG_TIMEOUT,
    TurnReleaseReason.STREAM_ERROR,
    TurnReleaseReason.CANCELLATION,
    // letta-mobile-by4vm.7: before it had its own reason, a throwing input send was
    // released as a cancellation; it keeps that abort rule.
    TurnReleaseReason.INPUT_SEND_FAILED,
)

/** Reasons that abort only a run this lease saw (no run-id-less abort of someone else's). */
private val NEEDS_OWN_RUN_REASONS = setOf(TurnReleaseReason.CANCELLATION, TurnReleaseReason.INPUT_SEND_FAILED)

/** Terminals the engine synthesized itself; they are not evidence the server turn ended. */
private val LOCAL_TERMINAL_SOURCES = setOf("idle_timeout", "input_rejected")
