package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Event
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

internal fun State.bind(event: Event.Bound): Step =
    if (runId != null && runId != event.runId) Step(this)
    else Step(copy(runId = event.runId, phase = TurnLeasePhase.Streaming, queuedInput = null))
