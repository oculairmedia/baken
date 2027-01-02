package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

/** queue / abort: only the named owner may dispatch an abort. */
internal fun State.stop(event: Event.Stop): Step {
    if (abortRequested) return Step(this)
    if (event.runId != null && runId != event.runId) return Step(this)
    return Step(copy(abortRequested = true), listOf(Effect.SendAbort(event.runId)))
}

internal fun State.aborted(event: Event.Aborted): Step {
    if (!abortRequested) return Step(this)
    val confirmed = event.success && event.aborted
    val effects = abortEffects(event.named, event.success, event.aborted)
    return Step(copy(abortRequested = confirmed, approvals = if (confirmed) emptyMap() else approvals), effects)
}

internal fun abortEffects(named: Boolean, success: Boolean, aborted: Boolean): List<Effect> = buildList {
    if (!success) return@buildList
    if (!named || aborted) add(Effect.SettleAbort)
    if (aborted) add(Effect.ClearApprovals)
}
