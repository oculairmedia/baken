package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.model.UiToolCall

internal data class RunContentProjection(
    val messages: List<UiMessage>,
    val reasoning: List<UiMessage>,
    val toolCalls: List<UiToolCall>,
    val narration: List<UiMessage>,
)

internal fun projectRunContent(messages: List<UiMessage>): RunContentProjection = RunContentProjection(
    messages = messages,
    reasoning = messages.filter { it.isReasoning && it.content.isNotBlank() },
    toolCalls = messages.flatMap { it.toolCalls.orEmpty() },
    narration = messages.filter {
        !it.isReasoning && it.toolCalls.isNullOrEmpty() && it.content.isNotBlank()
    },
)
