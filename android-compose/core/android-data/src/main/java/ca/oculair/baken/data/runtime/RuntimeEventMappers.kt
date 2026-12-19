package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.BridgeTurnStatus
import ca.oculair.baken.data.model.ApprovalRequestMessage
import ca.oculair.baken.data.model.ApprovalResponseMessage
import ca.oculair.baken.data.model.ApprovalResult
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ErrorMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.ReasoningMessage
import ca.oculair.baken.data.model.StopReason
import ca.oculair.baken.data.model.SystemMessage
import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.data.model.UsageStatistics
import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.transport.WsTimelineEvent
import ca.oculair.baken.runtime.BackendDescriptor
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventSource
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.ToolApprovalDecision
import ca.oculair.baken.runtime.ToolApprovalDecisionValue
import ca.oculair.baken.runtime.ToolApprovalId
import ca.oculair.baken.runtime.ToolApprovalRequest
import ca.oculair.baken.runtime.ToolApprovalScope
import ca.oculair.baken.runtime.ToolCallId
import ca.oculair.baken.runtime.ToolExecutionStatus
import ca.oculair.baken.runtime.ToolName

fun WsTimelineEvent.toRuntimeEventDrafts(
    backend: BackendDescriptor,
    fallbackAgentId: AgentId? = null,
    fallbackConversationId: ConversationId? = null,
): List<RuntimeEventDraft> = when (this) {
    is WsTimelineEvent.TurnStarted -> listOf(
        runtimeDraft(
            backend = backend,
            agentId = AgentId(agentId),
            conversationId = ConversationId(conversationId),
            runId = RunId(runId),
            source = RuntimeEventSource.ExternalTransport,
            payload = RuntimeEventPayload.RunLifecycleChanged(RuntimeRunStatus.Started),
        ),
    )

    is WsTimelineEvent.TurnDone,
    is WsTimelineEvent.StopReason,
    is WsTimelineEvent.Error -> listOf(
        runtimeDraft(
            backend = backend,
            agentId = fallbackAgentId,
            conversationId = fallbackConversationId,
            runId = lifecycleRunId(),
            source = RuntimeEventSource.ExternalTransport,
            payload = toLifecyclePayload(),
        ),
    )

    is WsTimelineEvent.UsageStatistics -> listOf(
        runtimeDraft(
            backend = backend,
            agentId = fallbackAgentId,
            conversationId = fallbackConversationId,
            runId = runId.toRunIdOrNull(),
            source = RuntimeEventSource.ExternalTransport,
            payload = RuntimeEventPayload.ExternalTransportFrame(
                frameId = "usage-$turnId",
                transportMessageId = runId,
                body = "usage:$totalTokens",
            ),
        ),
    )

    is WsTimelineEvent.MessageDelta -> message.toRuntimeEventDrafts(
        backend = backend,
        fallbackAgentId = fallbackAgentId,
        fallbackConversationId = fallbackConversationId,
        source = RuntimeEventSource.ExternalTransport,
    )

    is WsTimelineEvent.RunActivity -> listOf(toRuntimeEventDraft(backend, fallbackAgentId, fallbackConversationId))

    is WsTimelineEvent.GoalsUpdated,
    is WsTimelineEvent.AgentUpdated,
    is WsTimelineEvent.TurnQueued,
    is WsTimelineEvent.SubscribeDone,
    is WsTimelineEvent.Disconnected -> emptyList()
}

private fun WsTimelineEvent.lifecycleRunId(): RunId? = when (this) {
    is WsTimelineEvent.TurnDone -> runId.toRunIdOrNull()
    is WsTimelineEvent.StopReason -> runId.toRunIdOrNull()
    is WsTimelineEvent.Error -> runId?.toRunIdOrNull()
    else -> null
}

private fun WsTimelineEvent.toLifecyclePayload(): RuntimeEventPayload.RunLifecycleChanged = when (this) {
    is WsTimelineEvent.TurnDone -> RuntimeEventPayload.RunLifecycleChanged(
        status = status.toRuntimeRunStatus(),
        reason = if (lossy) "lossy:$dropCount" else null,
    )
    is WsTimelineEvent.StopReason -> RuntimeEventPayload.RunLifecycleChanged(
        status = RuntimeRunStatus.Running,
        reason = stopReason,
    )
    is WsTimelineEvent.Error -> RuntimeEventPayload.RunLifecycleChanged(
        status = RuntimeRunStatus.Failed,
        reason = "$code: $message",
    )
    else -> RuntimeEventPayload.RunLifecycleChanged(RuntimeRunStatus.Running)
}

fun LettaMessage.toRuntimeEventDrafts(
    backend: BackendDescriptor,
    fallbackAgentId: AgentId? = null,
    fallbackConversationId: ConversationId? = null,
    source: RuntimeEventSource = RuntimeEventSource.RemoteLetta,
): List<RuntimeEventDraft> {
    val runId = runId?.toRunIdOrNull()
    fun draft(payload: RuntimeEventPayload): RuntimeEventDraft =
        runtimeDraft(
            backend = backend,
            agentId = fallbackAgentId,
            conversationId = fallbackConversationId,
            runId = runId,
            source = source,
            payload = payload,
        )

    return when (this) {
        is UserMessage -> listOf(
            draft(
                RuntimeEventPayload.RemoteStreamFrame(
                    frameId = id,
                    messageId = id,
                    messageType = messageType,
                    body = content,
                ),
            ),
        )

        is AssistantMessage -> listOf(
            draft(
                RuntimeEventPayload.RemoteStreamFrame(
                    frameId = id,
                    messageId = id,
                    messageType = messageType,
                    body = content,
                ),
            ),
        )

        is ReasoningMessage -> listOf(
            draft(
                RuntimeEventPayload.RemoteStreamFrame(
                    frameId = id,
                    messageId = id,
                    messageType = messageType,
                    body = reasoning,
                ),
            ),
        )

        is SystemMessage -> listOf(
            draft(
                RuntimeEventPayload.RemoteStreamFrame(
                    frameId = id,
                    messageId = id,
                    messageType = messageType,
                    body = content,
                ),
            ),
        )

        is ToolCallMessage -> effectiveToolCalls.map { toolCall ->
            draft(toolCall.toToolCallObservedPayload(messageId = id))
        }

        is ApprovalRequestMessage -> effectiveToolCalls.flatMapIndexed { index, toolCall ->
            val callPayload = draft(toolCall.toToolCallObservedPayload(messageId = id))
            val approvalPayload = if (index == 0) {
                listOf(draft(toApprovalRequestedPayload(toolCall)))
            } else {
                emptyList()
            }
            listOf(callPayload) + approvalPayload
        }.ifEmpty {
            listOf(
                draft(
                    RuntimeEventPayload.RemoteStreamFrame(
                        frameId = id,
                        messageId = id,
                        messageType = messageType,
                        body = "approval_request",
                    ),
                ),
            )
        }

        is ToolReturnMessage -> listOf(
            draft(
                RuntimeEventPayload.ToolReturnObserved(
                    toolCallId = ToolCallId(toolReturn.toolCallId.ifBlank { id }),
                    status = toolReturn.status.toToolExecutionStatus(isErr),
                    body = toolReturn.funcResponse ?: "",
                ),
            ),
        )

        is ApprovalResponseMessage -> approvals.orEmpty().mapNotNull { approval ->
            approval.toApprovalResolvedPayload(approvalRequestId)?.let(::draft)
        }.ifEmpty {
            listOf(
                draft(
                    RuntimeEventPayload.RemoteStreamFrame(
                        frameId = id,
                        messageId = id,
                        messageType = messageType,
                        body = reason ?: "approval_response",
                    ),
                ),
            )
        }

        is ErrorMessage -> listOf(
            draft(
                RuntimeEventPayload.RunLifecycleChanged(
                    status = RuntimeRunStatus.Failed,
                    reason = text,
                ),
            ),
        )

        is StopReason -> listOf(
            draft(
                RuntimeEventPayload.RunLifecycleChanged(
                    status = RuntimeRunStatus.Running,
                    reason = reason,
                ),
            ),
        )

        is UsageStatistics -> listOf(
            draft(
                RuntimeEventPayload.RemoteStreamFrame(
                    frameId = id,
                    messageId = id,
                    messageType = messageType,
                    body = "usage:${totalTokens ?: 0}",
                ),
            ),
        )

        else -> emptyList()
    }
}

/** letta-mobile-bzvro.7: the status line's events, as the engine produced them. */
private fun WsTimelineEvent.RunActivity.toRuntimeEventDraft(
    backend: BackendDescriptor,
    fallbackAgentId: AgentId?,
    fallbackConversationId: ConversationId?,
): RuntimeEventDraft = runtimeDraft(
    backend = backend,
    agentId = agentId?.let(::AgentId) ?: fallbackAgentId,
    conversationId = fallbackConversationId,
    runId = runId?.toRunIdOrNull(),
    source = RuntimeEventSource.ExternalTransport,
    payload = payload,
)

private fun runtimeDraft(
    backend: BackendDescriptor,
    agentId: AgentId?,
    conversationId: ConversationId?,
    runId: RunId?,
    source: RuntimeEventSource,
    payload: RuntimeEventPayload,
): RuntimeEventDraft = RuntimeEventDraft(
    backendId = backend.backendId,
    runtimeId = backend.runtimeId,
    agentId = agentId,
    conversationId = conversationId,
    runId = runId,
    source = source,
    payload = payload,
)

private fun ToolCall.toToolCallObservedPayload(messageId: String): RuntimeEventPayload.ToolCallObserved =
    RuntimeEventPayload.ToolCallObserved(
        toolCallId = ToolCallId(effectiveId.ifBlank { messageId }),
        toolName = ToolName(name?.takeIf { it.isNotBlank() } ?: "tool"),
        argumentsJson = arguments,
    )

private fun ApprovalRequestMessage.toApprovalRequestedPayload(
    toolCall: ToolCall,
): RuntimeEventPayload.ApprovalRequested {
    val callId = ToolCallId(toolCall.effectiveId.ifBlank { id })
    val toolName = ToolName(toolCall.name?.takeIf { it.isNotBlank() } ?: "tool")
    return RuntimeEventPayload.ApprovalRequested(
        request = ToolApprovalRequest(
            approvalId = ToolApprovalId(id),
            callId = callId,
            toolName = toolName,
            prompt = "Approve ${toolName.value}?",
            argumentsPreview = toolCall.arguments,
        ),
    )
}

private fun ApprovalResult.toApprovalResolvedPayload(
    approvalRequestId: String?,
): RuntimeEventPayload.ApprovalResolved? {
    val requestId = approvalRequestId?.takeIf { it.isNotBlank() } ?: return null
    val callId = toolCallId?.takeIf { it.isNotBlank() } ?: requestId
    return RuntimeEventPayload.ApprovalResolved(
        decision = ToolApprovalDecision(
            approvalId = ToolApprovalId(requestId),
            callId = ToolCallId(callId),
            decision = when {
                approve == false -> ToolApprovalDecisionValue.Denied
                status.equals("denied", ignoreCase = true) -> ToolApprovalDecisionValue.Denied
                else -> ToolApprovalDecisionValue.Approved
            },
            scope = ToolApprovalScope.Once,
            response = reason ?: toolReturn,
        ),
    )
}

private fun BridgeTurnStatus.toRuntimeRunStatus(): RuntimeRunStatus = when (this) {
    BridgeTurnStatus.Completed -> RuntimeRunStatus.Completed
    BridgeTurnStatus.Cancelled -> RuntimeRunStatus.Cancelled
    BridgeTurnStatus.Failed -> RuntimeRunStatus.Failed
    is BridgeTurnStatus.Unknown -> RuntimeRunStatus.Running
}

private fun String.toToolExecutionStatus(isErr: Boolean?): ToolExecutionStatus = when (lowercase()) {
    "success", "succeeded", "ok", "done" -> ToolExecutionStatus.Succeeded
    "failed", "failure", "error" -> ToolExecutionStatus.Failed
    "cancelled", "canceled" -> ToolExecutionStatus.Cancelled
    "running" -> ToolExecutionStatus.Running
    else -> if (isErr == true) ToolExecutionStatus.Failed else ToolExecutionStatus.Succeeded
}

private fun String.toRunIdOrNull(): RunId? = takeIf { it.isNotBlank() }?.let(::RunId)
