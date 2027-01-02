package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.ToolCallId
import ca.oculair.baken.runtime.ToolName
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope

internal fun AppServerTurnEngine.trackToolCallAndApprovalIds(
    draft: RuntimeEventDraft,
    wiring: TurnDraftWiring,
    ledger: TurnDraftProcessor,
) {
    val key = wiring.lease.slot.key
    when (val payload = draft.payload) {
        is RuntimeEventPayload.ToolCallObserved -> ledger.emitted.add(payload.toolCallId.value)
        is RuntimeEventPayload.ApprovalRequested -> {
            ledger.emitted.add(payload.request.callId.value)
            approvals.park(key, payload.request)
            approvals.record(key, ApprovalRegistry.Gate(payload.request.callId.value, payload.request.approvalId.value))
        }
        is RuntimeEventPayload.ToolReturnObserved -> {
            ledger.returned.add(payload.toolCallId.value)
            approvals.resolve(key, payload.toolCallId.value)
        }
        is RuntimeEventPayload.RemoteStreamFrame -> {
            extractToolCallId(payload.body)?.let { ledger.emitted.add(it) }
            resolveStreamedToolReturn(payload, key, ledger)
            recordStreamedApprovalGate(draft, payload, wiring, ledger)
        }
        else -> {}
    }
}
internal fun AppServerTurnEngine.resolveStreamedToolReturn(
    payload: RuntimeEventPayload.RemoteStreamFrame,
    key: TurnRuntimeKey,
    ledger: TurnDraftProcessor,
) {
    if (payload.messageType != "tool_return_message") return
    extractToolCallId(payload.body)?.let {
        ledger.returned.add(it)
        approvals.resolve(key, it)
    }
}
internal fun AppServerTurnEngine.recordStreamedApprovalGate(
    draft: RuntimeEventDraft,
    payload: RuntimeEventPayload.RemoteStreamFrame,
    wiring: TurnDraftWiring,
    ledger: TurnDraftProcessor,
) {
    if (payload.messageType != "approval_request_message") return
    val approval = draft.toApprovalAutoAllowRequest() ?: return
    val callId = approval.toolCallId ?: return
    val key = wiring.lease.slot.key
    val known = callId in ledger.returned || approvals.approvalIdFor(callId) != null
    if (known || !gatesStreamedApproval(approval, approvalMode(wiring.command))) return
    approvals.park(key, PendingApprovalDetails(approval.requestId, callId, approval.toolName ?: "tool"))
    approvals.record(key, ApprovalRegistry.Gate(callId, approval.requestId))
}
internal class TurnDraftWiring(
    val scope: AppServerRuntimeScope,
    val command: TurnCommand,
    val lease: LeaseRef,
    val completion: TurnCompletion,
)
internal fun AppServerTurnEngine.newTurnDraftProcessor(
    wiring: TurnDraftWiring,
    emitDraft: suspend (RuntimeEventDraft) -> Unit,
    coroutineScope: CoroutineScope,
): TurnDraftProcessor =
    TurnDraftProcessor(
        callbacks = TurnDraftCallbacks(
            autoApprovedDraft = { draft ->
                autoApprovedToolCallDraft(wiring.scope, wiring.command, draft)?.let { approved ->
                    wiring.command.draftFor(runId = draft.runId, payload = approved)
                }
            },
            track = { draft, ledger -> trackToolCallAndApprovalIds(draft, wiring, ledger) },
            clearApprovals = { approvals.clearKey(wiring.lease.slot.key) },
            emit = emitDraft,
            settle = { ledger, reason ->
                settleDanglingToolCalls(wiring.command, ledger.emitted, ledger.returned, emitDraft, reason)
            },
            completedDraft = { runId -> wiring.command.completedDraft(runId) },
            recordTerminal = { draft, frameSeq ->
                recordTerminalLifecycle(draft, wiring.command, frameSeq, wiring.lease)
            },
            noteCompleted = { frameSeq -> noteCompletedSettle(frameSeq, wiring.lease) },
            complete = { wiring.completion.complete(TurnOutcome.Completed) },
            settleDelayMs = terminalSettleQuietMs,
            isComplete = { wiring.completion.isSettled },
            awaitingMode = { relayModes != null && relayModes.invoke(wiring.command) == null },
        ),
        coroutineScope = coroutineScope,
        identity = turnStreamIdentityFor(wiring.lease.queuedInput.clientMessageId),
    )
internal suspend fun AppServerTurnEngine.autoApprovedToolCallDraft(
    scope: AppServerRuntimeScope,
    command: TurnCommand,
    draft: RuntimeEventDraft,
): RuntimeEventPayload.ToolCallObserved? {
    if (relayModes != null && draft.payload is RuntimeEventPayload.ApprovalRequested) return null
    if (!autoApproveIfAllowed(scope, command, draft)) return null
    val approval = draft.toApprovalAutoAllowRequest() ?: return null
    return RuntimeEventPayload.ToolCallObserved(
        toolCallId = ToolCallId(approval.toolCallId ?: approval.requestId),
        toolName = ToolName(approval.toolName ?: "tool"),
        argumentsJson = draft.approvalArgumentsPreview(),
    )
}
internal suspend fun AppServerTurnEngine.autoApproveIfAllowed(
    scope: AppServerRuntimeScope,
    command: TurnCommand,
    draft: RuntimeEventDraft,
): Boolean {
    val approval = draft.toApprovalAutoAllowRequest() ?: return false
    if (!autoAllowApprovals || !approval.autoAllowPermitted(approvalMode(command))) return false
    Telemetry.event(
        "IrohTurn", "approval.auto_allow",
        "approvalId" attr approval.requestId,
        "toolCallId" attr (approval.toolCallId ?: ""),
        "tool" attr (approval.toolName ?: ""),
        "source" attr approval.source,
    )
    val claimGeneration = connectionGenerationProvider()
    if (approval.isInformationalUnderUnrestricted()) {
        recordAutoAllowSkippedUnrestricted(approval)
        markInboundControlAnswered(approval.requestId, claimGeneration)
        return true
    }
    submitApprovalResponse(approval.autoAllowSubmission(scope), claimGeneration = claimGeneration)
    return true
}
