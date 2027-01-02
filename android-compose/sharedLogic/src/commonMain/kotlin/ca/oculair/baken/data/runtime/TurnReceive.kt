package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.Kind
import ca.oculair.baken.data.runtime.TurnMachine.Received
import ca.oculair.baken.data.runtime.TurnMachine.State
import ca.oculair.baken.data.runtime.TurnMachine.Step
import ca.oculair.baken.data.runtime.TurnMachine.Timer
import ca.oculair.baken.data.transport.appserver.AppServerStopReason

internal fun State.skip(reason: String) = Step(this, listOf(Effect.Skip(reason)))

/** receive: fence delivery before binding a run or resetting a deadline. */
internal fun State.receive(frame: Received, now: Long): Step {
    if (frame.generation != generation) return skip("stale_generation")
    if (frame.syncReply) return skip("sync_reply")
    if (frame.scope != null && policy.scope != null && frame.scope != policy.scope) return skip("scope")
    if (frame.childId != null) return copy(children = children + frame.childId).skip("child")
    if (frame.runId in children) return skip("child")
    if (runId != null && frame.runId != null && runId != frame.runId) return skip("foreign_run")
    if (frame.sequence in seen) return skip("duplicate")
    val accepted = copy(
        runId = runId ?: frame.runId,
        phase = TurnLeasePhase.Streaming,
        seen = frame.sequence?.let { (seen + it).toList().takeLast(256).toSet() } ?: seen,
    )
    return accepted.project(frame, now).watch(now)
}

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
        Kind.ApprovalRequest -> when {
            request == null -> skip("missing_request")
            request in approvals -> skip("duplicate_approval")
            policy.autoApprove -> Step(this, listOf(Effect.AnswerApproval(request, true)))
            else -> Step(copy(approvals = approvals + (request to id.orEmpty())), emit).cancel(Timer.Quiet)
        }
        Kind.ApprovalResponse -> if (request == null) skip("missing_request") else Step(copy(approvals = approvals - request), emit)
        Kind.TurnFinished, Kind.StopReason -> if (!AppServerStopReason.isTerminal(frame.stopReason)) Step(this, emit)
            else if (frame.kind == Kind.StopReason && policy.quietMs > 0) Step(copy(pendingTerminal = frame)).arm(Timer.Quiet, now + policy.quietMs)
            else terminal(frame)
        Kind.Error -> terminal(frame)
    }
}
