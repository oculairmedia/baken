package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

/** release: discard the lease but retain its token fence. */
internal fun State.release(): Step = Step(State(token = token, outcome = outcome), listOf(Effect.Release))
