package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine.Event

import ca.oculair.baken.util.attr
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.data.model.AgentId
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
    if (lease.current == null) return
    val current = lease.current ?: return
    lease.slot.apply(Event.Observed(lease.token, current.metadata().copy(
        lastTerminalScopeMatched = scopeMatched,
        lastTerminalSource = source,
        lastTerminalAtMs = nowMs(),
        lastTerminalSeq = seq ?: current.lastTerminalSeq,
    )))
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
        logSanitizedTerminalFailure(
            owner = lease.slot.owner,
            status = lifecycle.status,
            reason = lifecycle.reason,
            runId = draft.runId,
            agentId = command.agentId,
            conversationId = command.conversationId,
            modelHandle = command.metadata["model"]
                ?: command.metadata["handle"]
                ?: command.metadata["model_handle"],
        )
    }
}
internal fun AppServerTurnEngine.logSanitizedTerminalFailure(
    owner: AppServerTurnEngine.ActiveTurnOwner?,
    status: RuntimeRunStatus,
    reason: String?,
    runId: RunId?,
    agentId: AgentId,
    conversationId: ConversationId,
    modelHandle: String? = null,
) {
    val handle = modelHandle?.takeIf { it.isNotBlank() }
    val provider = handle?.let { ModelCatalogNormalizer.providerPrefix(it) }?.ifBlank { null }
    Telemetry.event(
        "AppServerTurnEngine",
        "terminal.failure",
        "status" attr status.name,
        "hasReason" attr !reason.isNullOrBlank(),
        "reasonKind" attr (terminalReasonKind(reason) ?: "<none>"),
        "exceptionType" attr (exceptionTypeToken(reason) ?: "<none>"),
        "provider" attr (provider ?: "<none>"),
        "handle" attr (handle ?: "<none>"),
        "runId" attr (runId?.value ?: owner?.runId ?: "<none>"),
        "agentId" attr agentId.value,
        "conversationId" attr conversationId.value,
        "processRole" attr (owner?.processRole ?: "<none>"),
        level = Telemetry.Level.WARN,
    )
}
