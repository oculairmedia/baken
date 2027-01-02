package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.effect.Kind
import ca.oculair.baken.data.turn.effect.Received
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step

internal fun State.skip(reason: String) = Step(this, listOf(Effect.Skip(reason)))

/** receive: fence delivery before binding a run or resetting a deadline. */
internal fun State.receive(frame: Received, now: Long): Step {
    rejectReason(frame)?.let { return skip(it) }
    if (frame.childId != null) return copy(children = children + frame.childId).skip("child")
    val effect = when (frame.kind) {
        Kind.Delta -> Effect.Emit(frame)
        Kind.ExternalTool -> Effect.RunExternalTool(requireNotNull(frame.toolId))
    }
    return Step(this, listOf(effect)).watch(now)
}

private fun State.differentScope(frame: Received): Boolean {
    val incoming = frame.scope ?: return false
    return policy.scope != null && incoming != policy.scope
}

internal fun State.receiveEvent(event: TurnMachine.Event.Frame): Step {
    if (generation < (event.liveGeneration ?: generation)) return Step(this, listOf(Effect.Superseded))
    val step = receive(event.received, event.now)
    if (event.cachedReply) return step.copy(
        state = step.state.copy(deadlines = deadlines),
        effects = step.effects.filterNot { it is Effect.StartTimer },
    )
    return step.copy(effects = step.effects.filterNot {
        it is Effect.StartTimer && (deadlines[it.kind] ?: Long.MAX_VALUE) <= it.at
    })
}

private fun State.rejectReason(frame: Received): String? {
    if (frame.generation != generation) return "stale_generation"
    if (frame.runId in children) return "child"
    if (frame.syncReply) return "sync_reply"
    return if (differentScope(frame)) "scope" else null
}
