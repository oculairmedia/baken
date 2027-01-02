package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.TurnMachine.Effect
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

/** runTurn: reject overlap before acquiring the next lease. */
internal fun State.admit(event: Event.Start): Step =
    if (phase != TurnLeasePhase.Terminal || event.token <= token) Step(this, listOf(Effect.Busy))
    else Step(State(event.token, event.generation, TurnLeasePhase.Preparing, event.policy), listOf(Effect.Acquire)).watch(event.now)
