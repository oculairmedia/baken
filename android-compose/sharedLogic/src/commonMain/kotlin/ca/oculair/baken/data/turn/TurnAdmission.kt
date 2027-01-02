package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

/** runTurn: reject overlap before acquiring the next lease. */
internal fun State.admit(event: Event.Start): Step =
    if (phase != TurnLeasePhase.Terminal || event.token in usedTokens) Step(this, listOf(Effect.Busy))
    else Step(State(event.token, event.generation, TurnLeasePhase.Preparing, event.policy), listOf(Effect.Acquire)).watch(event.now)

internal fun State.acquire(event: Event.AcquireLease): Step {
    if (phase != TurnLeasePhase.Terminal || event.token in usedTokens) return Step(this, listOf(Effect.Busy))
    val next = State(
        event.token, event.generation, TurnLeasePhase.Preparing, owner = event.owner,
        cachedScope = cachedScope, usedTokens = usedTokens + event.token,
    )
    return Step(next, listOf(Effect.Acquire))
}

internal fun State.changePhase(next: TurnLeasePhase): Step {
    if (next == TurnLeasePhase.Queued && phase != TurnLeasePhase.Streaming) return Step(this)
    if (phase == TurnLeasePhase.Retiring) return Step(this)
    val dequeued = phase == TurnLeasePhase.Queued && next == TurnLeasePhase.Streaming
    return Step(copy(phase = next, runId = if (dequeued) null else runId))
}

internal fun State.promote(run: String): Step {
    if (runId == run || run in superseded) return Step(this)
    return Step(copy(runId = run, superseded = runId?.let { superseded + it } ?: superseded))
}

internal fun State.retire(event: Event.Retire): Step =
    if (phase != event.expected || phase == TurnLeasePhase.Retiring) Step(this)
    else Step(copy(phase = TurnLeasePhase.Retiring), listOf(Effect.Retired))

internal fun State.note(event: Event.TerminalNoted): Step {
    val held = owner ?: return Step(this)
    return Step(copy(owner = held.copy(
        lastTerminal = event.status ?: held.lastTerminal,
        lastTerminalSource = event.source ?: held.lastTerminalSource,
        lastTerminalAtMs = event.at,
        lastTerminalSeq = event.seq ?: held.lastTerminalSeq,
        lastTerminalScopeMatched = event.scopeMatched ?: held.lastTerminalScopeMatched,
    )))
}
