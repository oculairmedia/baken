package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine.Event

import ca.oculair.baken.util.attr
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.data.model.ModelCatalogNormalizer
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.Telemetry

internal fun AppServerTurnEngine.noteOwnerScopeDecision(
    scopeMatched: Boolean,
    source: String,
    seq: Long?,
    lease: LeaseRef,
) {
    lease.slot.apply(Event.TerminalNoted(lease.token, null, source, nowMs(), seq, scopeMatched))
}
internal fun AppServerTurnEngine.noteCompletedSettle(frameSeq: Long?, lease: LeaseRef) {
    lease.slot.boundaryGate.noteSettled(lease.current?.runId)
    unsettled.settle(lease.slot.key)
    noteOwnerTerminal(
        OwnerTerminalNote(
            RuntimeRunStatus.Completed,
            source = "completed_settle",
            seq = frameSeq,
            scopeMatched = true,
        ),
        lease,
    )
}
internal fun AppServerTurnEngine.recordTerminalLifecycle(
    draft: RuntimeEventDraft,
    command: TurnCommand,
    frameSeq: Long?,
    lease: LeaseRef,
) {
    lease.slot.boundaryGate.noteSettledTerminal(draft, lease.current?.runId)
    val lifecycle = draft.payload as? RuntimeEventPayload.RunLifecycleChanged ?: return
    unsettled.settle(lease.slot.key)
    noteOwnerTerminal(
        OwnerTerminalNote(
            lifecycle.status,
            source = "terminal_lifecycle",
            seq = frameSeq,
            scopeMatched = true,
        ),
        lease,
    )
    if (lifecycle.status == RuntimeRunStatus.Failed ||
        lifecycle.status == RuntimeRunStatus.Cancelled
    ) {
        logSanitizedTerminalFailure(lease.slot.owner, lifecycle, draft.runId, command)
    }
}

private fun logSanitizedTerminalFailure(
    owner: AppServerTurnEngine.ActiveTurnOwner?,
    lifecycle: RuntimeEventPayload.RunLifecycleChanged,
    runId: RunId?,
    command: TurnCommand,
) {
    val reason = lifecycle.reason
    val handle = command.modelForTelemetry()
    val provider = handle?.let { ModelCatalogNormalizer.providerPrefix(it) }?.ifBlank { null }
    Telemetry.event(
        "AppServerTurnEngine",
        "terminal.failure",
        "status" attr lifecycle.status.name,
        "hasReason" attr !reason.isNullOrBlank(),
        "reasonKind" attr (terminalReasonKind(reason) ?: "<none>"),
        "exceptionType" attr (exceptionTypeToken(reason) ?: "<none>"),
        "provider" attr (provider ?: "<none>"),
        "handle" attr (handle ?: "<none>"),
        "runId" attr (runId?.value ?: owner?.runId ?: "<none>"),
        "agentId" attr command.agentId.value,
        "conversationId" attr command.conversationId.value,
        "processRole" attr (owner?.processRole ?: "<none>"),
        level = Telemetry.Level.WARN,
    )
}

private fun TurnCommand.modelForTelemetry() =
    (metadata["model"] ?: metadata["handle"] ?: metadata["model_handle"])?.takeIf { it.isNotBlank() }
