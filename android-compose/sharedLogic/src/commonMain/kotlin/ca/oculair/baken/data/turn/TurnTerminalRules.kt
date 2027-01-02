package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.TurnMachine.Effect
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

import ca.oculair.baken.data.turn.TurnMachine.Received

/** draft / collect: settle tools before publishing the final draft. */
internal fun State.terminal(frame: Received): Step {
    val status = frame.errorClass ?: AppServerStopReason.boundaryOf(frame.stopReason).toString()
    return finish(TurnOutcome.Completed, listOf(Effect.RecordTerminal(status, frame.kind.name), Effect.Emit(frame)))
}

internal fun State.finish(result: TurnOutcome, terminal: List<Effect> = emptyList()): Step {
    val effects = buildList {
        deadlines.keys.forEach { add(Effect.CancelTimer(it)) }
        openTools.forEach { add(Effect.SettleTool(it, result.releaseReason())) }
        addAll(terminal)
        add(Effect.StopCollection)
    }
    val nextPhase = if (owner == null) TurnLeasePhase.Retiring else phase
    return Step(copy(outcome = result, phase = nextPhase, deadlines = emptyMap(), openTools = emptySet()), effects)
}
