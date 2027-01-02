package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step

import ca.oculair.baken.data.runtime.TurnMachine.Received
import ca.oculair.baken.data.transport.appserver.AppServerStopReason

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
    return Step(copy(outcome = result, phase = TurnLeasePhase.Retiring, deadlines = emptyMap(), openTools = emptySet()), effects)
}
