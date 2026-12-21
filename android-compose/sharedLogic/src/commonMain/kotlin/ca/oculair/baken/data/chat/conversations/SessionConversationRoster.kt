package ca.oculair.baken.data.chat.conversations

import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.chat.runtime.persistedTitleCandidate
import ca.oculair.baken.data.chat.runtime.withConversationFirst
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/** An atomic view onto the session embedded in a platform surface, never a second copy. */
class SessionConversationRoster<S> internal constructor(
    private val state: MutableStateFlow<S>,
    private val read: (S) -> ChatSessionState,
    private val write: (S, ChatSessionState) -> S,
) {
    internal val current: ChatSessionState get() = read(state.value)

    internal fun edit(transform: (ChatSessionState) -> ChatSessionState) {
        state.update { surface -> write(surface, transform(read(surface))) }
    }

    internal fun row(conversation: ConversationId) = current.conversations.firstOrNull { it.id == conversation.value }
    /** Derive a first-prompt title only for the row still present in this roster. */
    fun titleCandidate(target: ConversationId?, text: String): String? = target?.let(::row)?.persistedTitleCandidate(text)

    /** Insert an explicitly resolved target and release the provisional selection for hydration. */
    fun installResolved(row: ChatConversationSummary, current: () -> Boolean): Boolean {
        val surface = state.updateAndGet { value ->
            val session = read(value)
            if (!current() || session.selectedConversationId != row.id) return@updateAndGet value
            write(value, session.copy(conversations = session.conversations.withConversationFirst(row), selectedConversationId = null))
        }
        if (!current()) return false
        val updated = read(surface)
        return updated.selectedConversationId == null && updated.conversations.any { it.id == row.id }
    }

    /** Surface a failure that has already passed the caller's ownership checks. */
    fun report(message: String) = edit { it.copy(errorMessage = message) }

    internal fun putBack(offer: ConversationDeletionUndo.Offer) = edit { session ->
        val roster = ConversationDeletionUndo.rosterWithRowPutBack(session.conversations, offer)
        if (roster == null) session else session.copy(conversations = roster)
    }
}
