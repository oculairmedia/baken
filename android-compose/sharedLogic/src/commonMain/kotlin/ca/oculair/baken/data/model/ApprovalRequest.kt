package ca.oculair.baken.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ApprovalRequest(
    @SerialName("tool_calls") val toolCalls: List<ToolCall>,
)
