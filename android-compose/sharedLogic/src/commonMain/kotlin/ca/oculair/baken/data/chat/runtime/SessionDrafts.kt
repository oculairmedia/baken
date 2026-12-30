package ca.oculair.baken.data.chat.runtime

/** Immutable so selection and draft changes commit in the same state-flow update. */
class SessionDrafts private constructor(private val entries: Map<Key, ChatComposerState>) {
    constructor() : this(emptyMap())

    private data class Key(val agent: String?, val conversation: String?)

    private fun ChatSessionState.key(id: String?) = Key(conversations.firstOrNull { it.id == id }?.agentId, id)

    fun switch(state: ChatSessionState, target: String?): ChatSessionState {
        val saved = entries.toMutableMap()
        val origin = state.key(state.selectedConversationId)
        if (state.composer.hasContent()) saved[origin] = state.composer else saved.remove(origin)
        val restored = saved.remove(state.key(target)) ?: ChatComposerState()
        return state.copy(selectedConversationId = target, composer = restored, parked = SessionDrafts(saved))
    }

    fun recover(state: ChatSessionState, id: String?, failed: ChatComposerState): ChatSessionState {
        if (id == state.selectedConversationId) {
            return if (state.composer.hasContent()) state else state.copy(composer = failed)
        }
        val key = state.key(id)
        return if (key in entries) state else state.copy(parked = SessionDrafts(entries + (key to failed)))
    }

    private fun ChatComposerState.hasContent() = text.isNotEmpty() || pendingImageAttachments.isNotEmpty()
}
