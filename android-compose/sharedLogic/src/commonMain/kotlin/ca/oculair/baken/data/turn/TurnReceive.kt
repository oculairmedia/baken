package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.effect.Kind
import ca.oculair.baken.data.turn.effect.Received
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Step
import ca.oculair.baken.data.turn.effect.Timer

internal fun State.skip(reason: String) = Step(this, listOf(Effect.Skip(reason)))

/** receive: fence delivery before binding a run or resetting a deadline. */
internal fun State.receive(frame: Received, now: Long): Step {
    rejectReason(frame)?.let { return skip(it) }
    if (frame.childId != null) return copy(children = children + frame.childId).skip("child")
    if (foreignRun(frame)) return skip("foreign_run")
    // Sequence belongs to the delivery cursor, not the identity of individual deltas.
    return bindFrame(frame).project(frame, now).watch(now)
}

private fun State.differentScope(frame: Received): Boolean {
    val incoming = frame.scope ?: return false
    return policy.scope != null && incoming != policy.scope
}

private fun State.foreignRun(frame: Received): Boolean {
    val incoming = frame.runId ?: return false
    if (frame.streamDelta) return false
    return runId != null && incoming != runId
}

private fun State.bindFrame(frame: Received): State =
    if (owner != null) this else copy(runId = runId ?: frame.runId, phase = TurnLeasePhase.Streaming)

/** controls and draft: keep the two sides of a streamed call in one ledger. */
private fun State.project(frame: Received, now: Long): Step {
    val id = frame.toolId
    val request = frame.requestId
    val emit = listOf(Effect.Emit(frame))
    return when (frame.kind) {
        Kind.Delta -> Step(this, emit).cancel(Timer.Quiet)
        Kind.ToolCall -> if (id == null) skip("missing_tool") else Step(copy(openTools = openTools + id), emit)
        Kind.ToolReturn -> if (id == null) skip("missing_tool") else Step(copy(
            openTools = openTools - id, approvals = approvals.filterValues { it != id },
        ), emit)
        Kind.ExternalTool -> if (id == null) skip("missing_tool") else Step(this, listOf(Effect.RunExternalTool(id)))
        Kind.ApprovalRequest -> approval(frame)
        Kind.ApprovalResponse -> if (request == null) skip("missing_request") else Step(copy(approvals = approvals - request), emit)
        Kind.TurnFinished, Kind.StopReason -> stopFrame(frame, now)
        Kind.Error -> terminal(frame)
    }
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

private fun State.approval(frame: Received): Step {
    val request = frame.requestId ?: return skip("missing_request")
    if (request in approvals) return skip("duplicate_approval")
    if (policy.autoApprove) return Step(this, listOf(Effect.AnswerApproval(request, true)))
    val pending = approvals + (request to frame.toolId.orEmpty())
    return Step(copy(approvals = pending), listOf(Effect.Emit(frame))).cancel(Timer.Quiet)
}

private fun State.stopFrame(frame: Received, now: Long): Step {
    if (!AppServerStopReason.isTerminal(frame.stopReason)) return Step(this, listOf(Effect.Emit(frame)))
    if (frame.kind == Kind.StopReason && policy.quietMs > 0) {
        return Step(copy(pendingTerminal = frame)).arm(Timer.Quiet, now + policy.quietMs)
    }
    return terminal(frame)
}

private fun State.rejectReason(frame: Received): String? {
    if (frame.generation != generation) return "stale_generation"
    if (frame.runId in children) return "child"
    if (frame.syncReply) return "sync_reply"
    return if (differentScope(frame)) "scope" else null
}
