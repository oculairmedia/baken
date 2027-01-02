package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CoroutineScope
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame

internal data class TurnFrameContext(
    val runtimeScope: AppServerRuntimeScope,
    val command: TurnCommand,
    val lease: LeaseRef,
    val draftProcessor: TurnDraftProcessor,
    val externalToolDispatchScope: CoroutineScope,
    val emit: suspend (RuntimeEventDraft) -> Unit,
    val completion: TurnCompletion,
) {
    val queuedFrames = QueuedLeaseFrameGate(lease.queuedInput)
}
internal suspend fun AppServerTurnEngine.completeAbruptTurn(context: TurnFrameContext, ending: AbruptTurnEnding) {
    if (context.completion.isSettled) return
    ending.ownerTerminalSource?.let { source ->
        recordDequeued(context.lease, source)
        noteOwnerTerminal(OwnerTerminalNote(ending.status, source = source), context.lease)
    }
    val ledger = context.draftProcessor
    settleDanglingToolCalls(
        context.command,
        ledger,
        context.emit,
        ending.reason,
    )
    context.draftProcessor.flushTail()
    context.emit(ending.draftFor(context.command))
    context.completion.complete(TurnOutcome.Completed)
}
internal suspend fun AppServerTurnEngine.completeScopeRejectedTurn(
    received: AppServerReceivedFrame,
    context: TurnFrameContext,
) {
    val status = handleScopeRejectedFrame(received, context.runtimeScope, context.lease) ?: return
    val reason = when (status) {
        RuntimeRunStatus.Cancelled -> "Tool execution interrupted by mismatched-scope cancellation"
        else -> "Tool execution interrupted by mismatched-scope failure"
    }
    val ledger = context.draftProcessor
    settleDanglingToolCalls(context.command, ledger, context.emit, reason)
    context.draftProcessor.flushTail()
    context.emit(context.command.draftForScopeRejectedTerminal(status))
    context.completion.complete(TurnOutcome.Completed)
}
internal fun AppServerTurnEngine.handleScopeRejectedFrame(
    received: AppServerReceivedFrame,
    scope: AppServerRuntimeScope,
    lease: LeaseRef,
): RuntimeRunStatus? {
    if (!lease.acceptsTerminal(received)) return null
    noteOwnerScopeDecision(
        scopeMatched = false,
        source = "scope_rejected_terminal",
        seq = received.eventSeqOrNull(),
        lease = lease,
    )
    Telemetry.event(
        "AppServerTurnEngine", "terminal.scope_rejected",
        "expectedAgent" attr scope.agentId,
        "expectedConv" attr scope.conversationId,
        "frameAgent" attr received.frame.runtime?.agentId,
        "frameConv" attr received.frame.runtime?.conversationId,
        "eventSeq" attr received.eventSeqOrNull(),
    )
    if (received.frame.runtime?.conversationId != scope.conversationId) return null
    val status = received.lifecycleStatusFromTerminal() ?: return null
    noteOwnerTerminal(
        OwnerTerminalNote(
            status,
            source = "authoritative_terminal_scope_mismatched",
            seq = received.eventSeqOrNull(),
            scopeMatched = false,
        ),
        lease,
    )
    return status
}
internal fun AppServerTurnEngine.isConnectionGenerationSuperseded(lease: LeaseRef): Boolean {
    val current = lease.current ?: return false
    return current.isBehind(connectionGenerationProvider())
}

private fun LeaseRef.acceptsTerminal(received: AppServerReceivedFrame): Boolean {
    if (!received.carriesLifecycleTerminal()) return false
    if (slot.bindRun(received, token) == RunOwnership.Foreign) return false
    return slot.runIdGate.accepts(received, token)
}
