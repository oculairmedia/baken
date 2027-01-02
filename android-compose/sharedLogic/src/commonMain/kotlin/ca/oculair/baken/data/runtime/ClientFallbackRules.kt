package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Event
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

internal fun State.reconnect(event: Event.Reconnected): Step {
    val start = interruptedAt ?: return Step(this)
    return if (event.now - start > event.grace) finish(TurnOutcome.StreamEnded)
    else Step(copy(interruptedAt = null))
}

internal fun State.idle(): Step =
    if (approvals.isEmpty()) finish(TurnOutcome.IdleTimedOut) else Step(this)
