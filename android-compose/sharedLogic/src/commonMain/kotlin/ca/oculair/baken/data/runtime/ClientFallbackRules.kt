package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Event
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.Timer

/** collect: client-only quiet, idle and reconnect deadlines. */
internal fun Step.arm(kind: Timer, at: Long) = Step(
    state.copy(deadlines = state.deadlines + (kind to at)), effects + Effect.StartTimer(kind, at),
)

internal fun Step.cancel(kind: Timer) = if (kind !in state.deadlines) this else Step(
    state.copy(deadlines = state.deadlines - kind), effects + Effect.CancelTimer(kind),
)

internal fun Step.watch(now: Long): Step =
    if (state.outcome != null || state.approvals.isNotEmpty() || state.policy.idleMs <= 0) cancel(Timer.Idle)
    else arm(Timer.Idle, now + state.policy.idleMs)

internal fun State.disconnect(now: Long): Step = if (interruptedAt != null) Step(this)
    else Step(copy(interruptedAt = now)).arm(Timer.Reconnect, now + policy.reconnectMs)

internal fun State.reconnect(event: Event.Reconnected): Step {
    val deadline = deadlines[Timer.Reconnect] ?: return Step(this)
    return if (event.now >= deadline) finish(TurnOutcome.StreamEnded)
    else Step(copy(interruptedAt = null)).cancel(Timer.Reconnect)
}

internal fun State.timer(event: Event.TimerFired): Step {
    val deadline = deadlines[event.kind] ?: return Step(this)
    if (event.now < deadline) return Step(this)
    return when (event.kind) {
        Timer.Idle -> finish(TurnOutcome.IdleTimedOut)
        Timer.Reconnect -> finish(TurnOutcome.StreamEnded)
        Timer.Quiet -> pendingTerminal?.let { terminal(it) } ?: Step(this)
    }
}
