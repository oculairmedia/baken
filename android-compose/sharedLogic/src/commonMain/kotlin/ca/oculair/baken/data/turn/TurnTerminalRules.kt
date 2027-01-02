package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

internal fun State.finish(result: TurnOutcome): Step {
    val effects = deadlines.keys.map { Effect.CancelTimer(it) } + Effect.StopCollection
    return Step(copy(outcome = result, deadlines = emptyMap()), effects)
}
