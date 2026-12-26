package ca.oculair.baken.data.mapper

import ca.oculair.baken.data.model.AppMessage
import ca.oculair.baken.data.model.ApprovalDecisionPayload
import ca.oculair.baken.data.model.ApprovalDecisionStatus
import ca.oculair.baken.data.model.ApprovalRequestMessage
import ca.oculair.baken.data.model.ApprovalRequestPayload
import ca.oculair.baken.data.model.ApprovalResponseMessage
import ca.oculair.baken.data.model.ApprovalResponsePayload
import ca.oculair.baken.data.model.ApprovalToolCallPayload
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.MessageType
import ca.oculair.baken.data.model.ReasoningMessage
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.data.model.ToolReturnMessageStatus
import ca.oculair.baken.data.model.UserMessage
import java.time.Instant

private data class ToolCallContext(
    val name: String,
    val arguments: String,
)

class MessageMappingState {
    private val toolCallsById = mutableMapOf<String, ToolCallContext>()

    internal fun remember(callId: String?, name: String?, arguments: String) {
        if (!callId.isNullOrBlank() && !name.isNullOrBlank()) {
            toolCallsById[callId] = ToolCallContext(name, arguments)
        }
    }

    internal fun toolNameForCall(callId: String?): String? = callId?.let { toolCallsById[it]?.name }
}

private fun List<LettaMessage>.mapToAppMessages(): List<AppMessage> {
    val state = MessageMappingState()
    return mapNotNull { it.mapToAppMessage(state) }
}

private fun LettaMessage.mapToAppMessage(state: MessageMappingState): AppMessage? {
    return when (this) {
        is UserMessage -> AppMessage(
            id = id,
            date = date.toInstantOrNow(),
            messageType = MessageType.USER,
            content = content,
            runId = runId,
            stepId = stepId,
            attachments = attachments,
        )
        is AssistantMessage -> {
            val generatedUi = extractGeneratedUi(contentRaw)
            AppMessage(
                id = id,
                date = date.toInstantOrNow(),
                messageType = MessageType.ASSISTANT,
                content = generatedUi?.fallbackText.orEmpty().ifBlank {
                    if (generatedUi != null) "" else content
                },
                runId = runId,
                stepId = stepId,
                generatedUi = generatedUi,
                attachments = attachments,
            )
        }
        is ReasoningMessage -> AppMessage(
            id = id,
            date = date.toInstantOrNow(),
            messageType = MessageType.REASONING,
            content = reasoning,
            runId = runId,
            stepId = stepId,
        )
        is ToolCallMessage -> mapToolCall(state)
        is ApprovalRequestMessage -> mapApprovalRequest(state)
        is ToolReturnMessage -> mapToolReturn(state)
        is ApprovalResponseMessage -> mapApprovalResponse()
        else -> null
    }
}

private fun ApprovalResponseMessage.mapApprovalResponse(): AppMessage =
    AppMessage(
        id = id,
        date = date.toInstantOrNow(),
        messageType = MessageType.APPROVAL_RESPONSE,
        content = "",
        runId = runId,
        stepId = stepId,
        approvalResponse = ApprovalResponsePayload(
            requestId = approvalRequestId,
            approved = approve,
            reason = reason,
            approvals = approvals.orEmpty().mapNotNull { approval ->
                val callId = approval.toolCallId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                ApprovalDecisionPayload(
                    callId,
                    approval.approve,
                    ApprovalDecisionStatus.fromWire(approval.status),
                    approval.reason,
                )
            },
        ),
    )

private fun ToolCallMessage.mapToolCall(state: MessageMappingState): AppMessage {
    val toolCall = effectiveToolCalls.firstOrNull()
    val callId = toolCall?.effectiveId
    val toolName = toolCall?.name
    val arguments = toolCall?.arguments.orEmpty()
    state.remember(callId, toolName, arguments)
    return AppMessage(
        id = id,
        date = date.toInstantOrNow(),
        messageType = MessageType.TOOL_CALL,
        content = arguments,
        runId = runId,
        stepId = stepId,
        toolName = toolName,
        toolCallId = callId,
    )
}

private fun ApprovalRequestMessage.mapApprovalRequest(state: MessageMappingState): AppMessage {
    val calls = effectiveToolCalls.map { toolCall ->
        val callId = toolCall.effectiveId
        val toolName = toolCall.name.orEmpty()
        val arguments = toolCall.arguments.orEmpty()
        state.remember(callId, toolName, arguments)
        ApprovalToolCallPayload(callId, toolName, arguments)
    }
    return AppMessage(
        id = id,
        date = date.toInstantOrNow(),
        messageType = MessageType.APPROVAL_REQUEST,
        content = "",
        runId = runId,
        stepId = stepId,
        approvalRequest = ApprovalRequestPayload(id, calls),
    )
}

private fun ToolReturnMessage.mapToolReturn(state: MessageMappingState): AppMessage {
    val callId = toolReturn.toolCallId
    return AppMessage(
        id = id,
        date = date.toInstantOrNow(),
        messageType = MessageType.TOOL_RETURN,
        content = toolReturn.funcResponse ?: "",
        runId = runId,
        stepId = stepId,
        toolName = state.toolNameForCall(callId) ?: name,
        toolCallId = callId,
        toolReturnStatus = ToolReturnMessageStatus.fromWire(toolReturn.status),
        attachments = attachments,
    )
}

private fun String?.toInstantOrNow(): Instant =
    try {
        this?.let(Instant::parse) ?: Instant.now()
    } catch (_: Exception) {
        Instant.now()
    }

/** Public mapping facade retained for callers while implementations stay direction-focused. */
fun List<LettaMessage>.toAppMessages(): List<AppMessage> = mapToAppMessages()

fun LettaMessage.toAppMessage(): AppMessage? = mapToAppMessage(MessageMappingState())

fun LettaMessage.toAppMessage(state: MessageMappingState): AppMessage? = mapToAppMessage(state)
