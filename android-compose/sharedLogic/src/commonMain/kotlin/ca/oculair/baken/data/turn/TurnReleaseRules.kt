package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

/** release: discard the lease but retain its token fence. */
internal fun State.release(): Step = Step(
    State(token = token, outcome = outcome, cachedScope = cachedScope, usedTokens = usedTokens), listOf(Effect.Release),
)
