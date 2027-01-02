package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.Event
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

/** runTurn: reject overlap before acquiring the next lease. */
internal fun State.admit(event: Event.Start): Step =
    if (phase != TurnLeasePhase.Terminal || event.token <= token) Step(this, listOf(Effect.Busy))
    else Step(State(event.token, event.generation, TurnLeasePhase.Preparing, event.policy), listOf(Effect.Acquire)).watch(event.now)
