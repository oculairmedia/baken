package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.ConversationId

/**
 * A new owner of the same listed chat needs a fresh selection generation, but still owns
 * its draft. Unknown targets and ordinary same-owner reselections stay no-ops.
 */
fun ChatSessionState.selectFocusedConversation(target: ConversationId, rebind: Boolean): ChatSessionState {
    val conversationId = target.value
    if (!rebind || selectedConversationId != conversationId) {
        return ChatSessionReducer.selectConversation(this, conversationId)
    }
    if (conversations.none { it.id == conversationId }) return this
    val detached = copy(selectedConversationId = null)
    return ChatSessionReducer.selectConversation(detached, conversationId).copy(composer = composer)
}
