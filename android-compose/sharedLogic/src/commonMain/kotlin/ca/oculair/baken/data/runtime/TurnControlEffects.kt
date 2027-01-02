package ca.oculair.baken.data.runtime

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.controller.fanout.InboundControlRequestRegistry
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventSource
import ca.oculair.baken.runtime.ToolCallId
import ca.oculair.baken.runtime.ToolExecutionStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame

internal fun AppServerTurnEngine.answerExternalToolCallIfPresent(
    received: AppServerReceivedFrame,
    lease: LeaseRef,
    dispatchScope: CoroutineScope,
) {
    val toolRequest = received.frame as? AppServerInboundFrame.ExternalToolCallRequest ?: return
    val validatedGeneration = validatedLeaseGeneration(lease)
    if (validatedGeneration == null) {
        Telemetry.event(
            "AppServerTurnEngine", "externalTool.leaseGenerationUnavailable",
            "requestId" attr toolRequest.requestId,
            "toolCallId" attr toolRequest.toolCallId,
            "leaseToken" attr lease.token,
            "key" attr lease.key.toString(),
            level = Telemetry.Level.WARN,
        )
        return
    }
    dispatchScope.launch {
        externalTools.answer(toolRequest, lease.token, validatedGeneration)
    }
}
internal fun AppServerTurnEngine.validatedLeaseGeneration(lease: LeaseRef): Long? {
    val current = lease.current ?: return null
    if (current.isBehind(connectionGenerationProvider())) return null
    return current.connectionGeneration
}
internal fun AppServerTurnEngine.claimInboundControlDelivery(
    frame: AppServerInboundFrame,
    leaseToken: Long,
    connectionGeneration: Long,
): Boolean {
    registerInboundControl(frame, connectionGeneration)
    val requestId = frame.requestId ?: return false
    return inboundControlRegistry.tryClaim(
        InboundControlRequestRegistry.RequestRef(
            requestId,
            (frame as? AppServerInboundFrame.ExternalToolCallRequest)?.toolCallId,
        ),
        leaseToken,
        connectionGeneration,
    )
}
internal fun AppServerTurnEngine.registerInboundControl(frame: AppServerInboundFrame, connectionGeneration: Long) {
    val requestId = frame.requestId ?: return
    val kind = when (frame) {
        is AppServerInboundFrame.ExternalToolCallRequest ->
            InboundControlRequestRegistry.Kind.ExternalTool
        is AppServerInboundFrame.ControlRequest ->
            InboundControlRequestRegistry.Kind.Approval
        else -> return
    }
    val toolCallId = (frame as? AppServerInboundFrame.ExternalToolCallRequest)?.toolCallId
    inboundControlRegistry.register(
        InboundControlRequestRegistry.RegisterRequest(
            requestId = requestId,
            kind = kind,
            connectionGeneration = connectionGeneration,
            agentId = frame.runtime?.agentId
                ?: (frame as? AppServerInboundFrame.ControlRequest)?.agentId,
            conversationId = frame.runtime?.conversationId
                ?: (frame as? AppServerInboundFrame.ControlRequest)?.conversationId,
            toolCallId = toolCallId,
        ),
    )
}
internal suspend fun AppServerTurnEngine.settleDanglingToolCalls(
    command: TurnCommand,
    ledger: TurnDraftProcessor,
    emitDraft: suspend (RuntimeEventDraft) -> Unit,
    settlementReason: String?,
) {
    val dangling = ledger.emitted - ledger.returned
    if (dangling.isEmpty()) return
    ledger.returned += dangling
    publishSettlements(command, dangling, emitDraft, settlementReason)
}

internal suspend fun publishSettlements(
    command: TurnCommand,
    dangling: Set<String>,
    emitDraft: suspend (RuntimeEventDraft) -> Unit,
    settlementReason: String?,
) {
    val reasonText = settlementReason ?: "Tool execution interrupted by turn completion"
    for (toolCallId in dangling) {
        val syntheticReturn = RuntimeEventDraft(
            backendId = command.backendId,
            runtimeId = command.runtimeId,
            agentId = command.agentId,
            conversationId = command.conversationId,
            runId = null,
            source = RuntimeEventSource.LocalRuntime,
            payload = RuntimeEventPayload.ToolReturnObserved(
                toolCallId = ToolCallId(toolCallId),
                status = ToolExecutionStatus.Failed,
                body = reasonText,
            ),
        )
        emitDraft(syntheticReturn)
        Telemetry.event(
            "IrohTurn",
            "settlement.synthesized",
            "toolCallId" attr toolCallId,
            "reason" attr reasonText,
        )
    }
}
