package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

internal fun State.finish(result: TurnOutcome): Step =
    Step(copy(outcome = result, phase = TurnLeasePhase.Retiring), listOf(Effect.StopCollection))
