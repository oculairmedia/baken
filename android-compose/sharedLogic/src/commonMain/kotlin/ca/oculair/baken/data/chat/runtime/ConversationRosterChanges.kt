package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.ConversationId

/** Put a newly created or explicitly resolved row first, replacing any stale listing. */
fun List<ChatConversationSummary>.withConversationFirst(row: ChatConversationSummary): List<ChatConversationSummary> =
    listOf(row) + filterNot { it.id == row.id }

/** Archive retains the selection; other deletes leave an unavailable target instead of opening a neighbour. */
internal fun ChatSessionState.applyConversationDelete(target: ConversationId, behavior: ConversationDeleteBehavior): ChatSessionState {
    if (behavior == ConversationDeleteBehavior.MovesToArchived) {
        return copy(conversations = conversations.map { if (it.id == target.value) it.copy(archived = true) else it })
    }
    val removed = withoutUnsentConversation(target)
    if (selectedConversationId != target.value) return removed
    val status = if (removed.conversations.isEmpty()) ChatConnectionState.NoConversations else ChatConnectionState.Live
    return removed.copy(connectionState = status)
}

/** Discarding an unsent chat preserves the reducer's connection state, even if selected. */
fun ChatSessionState.withoutUnsentConversation(target: ConversationId): ChatSessionState {
    val removed = ChatSessionReducer.conversationDeleted(this, target.value)
    if (selectedConversationId != target.value) return removed
    return removed.copy(
        selectedConversationId = target.value,
        selectionGeneration = selectionGeneration + 1,
        isLoading = false,
        isSending = false,
        errorMessage = "This conversation is unavailable.",
    )
}
