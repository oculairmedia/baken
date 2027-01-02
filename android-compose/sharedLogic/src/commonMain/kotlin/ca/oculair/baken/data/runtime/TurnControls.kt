package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.Event
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

internal fun State.approval(event: Event.Approval): Step = Step(copy(
    approvals = if (event.tool == null) approvals - event.id else approvals + (event.id to event.tool),
))

internal fun State.stop(event: Event.Stop): Step =
    if (abortRequested || event.runId != null && runId != event.runId) Step(this)
    else Step(copy(abortRequested = true), listOf(Effect.Abort))

internal fun State.aborted(event: Event.Aborted): Step {
    if (!abortRequested) return Step(this)
    val confirmed = event.success && event.aborted
    val effects = buildList {
        if (event.success && (!event.named || event.aborted)) add(Effect.SettleAbort)
        if (confirmed) add(Effect.ClearApprovals)
    }
    return Step(copy(abortRequested = confirmed, approvals = if (confirmed) emptyMap() else approvals), effects)
}
