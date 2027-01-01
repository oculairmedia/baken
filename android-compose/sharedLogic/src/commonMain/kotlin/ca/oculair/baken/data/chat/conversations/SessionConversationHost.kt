package ca.oculair.baken.data.chat.conversations

import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.chat.runtime.ChatGateway
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.chat.runtime.ConversationDeleteBehavior
import ca.oculair.baken.data.chat.runtime.ConversationSummary
import ca.oculair.baken.data.chat.runtime.applyConversationDelete
import ca.oculair.baken.data.chat.runtime.chatFailureMessage
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.CurrentFocusRequest
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.shell.reportDeletedConversation
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Row actions for a host whose surface [S] embeds a chat session. Read and write the session
 * inside the surface's atomic update so selection, messages and roster never diverge.
 */
abstract class SessionConversationHost<S>(
    state: MutableStateFlow<S>,
    read: (S) -> ChatSessionState,
    write: (S, ChatSessionState) -> S,
) : ConversationListHost {
    val roster = SessionConversationRoster(state, read, write)
    protected abstract val workspace: ShellWorkspaceState?
    protected abstract fun persistArchive(conversation: ConversationId, archived: Boolean)
    protected abstract fun forget(conversation: ConversationId, behavior: ConversationDeleteBehavior)
    protected abstract fun retireSelection(conversation: ConversationId)

    private val pending = mutableMapOf<ConversationId, Pair<ChatConversationSummary?, Long>>()
    private val inFlight = MutableStateFlow<Set<String>>(emptySet())
    val deleting = inFlight.asStateFlow()
    val undo = ConversationDeletionUndo()
    override val gatewayChanges = state.map { }

    override fun origin(): ConversationOrigin? {
        val session = roster.current
        val selected = session.conversations.firstOrNull { it.id == session.selectedConversationId } ?: return null
        return ConversationOrigin(ConversationId(selected.id), selected.agentId?.takeIf(String::isNotBlank)?.let(::AgentId))
    }

    override fun listedTitle(conversation: ConversationId): String? = roster.row(conversation)?.title

    override fun showTitle(conversation: ConversationId, title: ConversationSummary, onlyIf: ConversationSummary?) {
        roster.edit { session ->
            session.copy(conversations = session.conversations.map { item ->
                val matches = onlyIf == null || item.title == onlyIf.value
                if (item.id == conversation.value && matches) item.copy(title = title.value) else item
            })
        }
    }

    override fun showArchived(conversation: ConversationId, archived: Boolean) {
        persistArchive(conversation, archived)
        roster.edit { session ->
            session.copy(conversations = session.conversations.map { item ->
                if (item.id == conversation.value) item.copy(archived = archived) else item
            })
        }
    }

    override fun showError(message: String) {
        if (!isClosed) roster.report(message)
    }

    /** Discard pending state and advance the generation when the gateway changes. */
    fun resetDeletes() {
        inFlight.value = emptySet()
        pending.clear()
        undo.backendChanged()
    }

    /** A backend can be rebound even with the same conversation IDs, so fence the whole callback. */
    fun capture(source: ChatGateway, token: CurrentFocusRequest?): ConversationListHost {
        val generation = undo.backendGeneration
        return object : ConversationListHost by this {
            private fun matches() = source === this@SessionConversationHost.gateway && generation == undo.backendGeneration
            override val gateway = source
            override val isClosed get() = this@SessionConversationHost.isClosed || !matches()
            override fun showError(message: String) {
                if (matches()) this@SessionConversationHost.showError(message)
            }
            override suspend fun endDelete(conversation: ConversationId, behavior: ConversationDeleteBehavior?) {
                if (matches()) finishDelete(conversation, behavior, token)
            }
        }
    }

    override fun beginDelete(conversation: ConversationId): Boolean {
        if (conversation.value in inFlight.value) return false
        inFlight.update { it + conversation.value }
        pending[conversation] = roster.row(conversation) to undo.backendGeneration
        return true
    }

    override suspend fun endDelete(conversation: ConversationId, behavior: ConversationDeleteBehavior?) =
        finishDelete(conversation, behavior, null)

    private fun finishDelete(conversation: ConversationId, behavior: ConversationDeleteBehavior?, token: CurrentFocusRequest?) {
        try {
            if (behavior == null) return
            if (!isClosed) applyDelete(conversation, behavior)
            if (behavior != ConversationDeleteBehavior.MovesToArchived) workspace?.reportDeletedConversation(token, conversation)
        } finally {
            pending.remove(conversation)
            inFlight.update { it - conversation.value }
        }
    }

    private fun applyDelete(conversation: ConversationId, behavior: ConversationDeleteBehavior) {
        val (listed, generation) = pending.remove(conversation) ?: (null to undo.backendGeneration)
        if (generation != undo.backendGeneration) return
        forget(conversation, behavior)
        undo.offer(conversation, listed, behavior, generation)
        var deletedGeneration: Long? = null
        roster.edit { session ->
            val removed = session.applyConversationDelete(conversation, behavior)
            deletedGeneration = removed.selectionGeneration.takeUnless { it == session.selectionGeneration }
            removed
        }
        if (deletedGeneration == roster.current.selectionGeneration) retireSelection(conversation)
    }
}

/** Restore the captured row immediately, before reconciling it with the same backend. */
fun SessionConversationHost<*>.restoreDeletedChat(
    scope: CoroutineScope,
    offer: ConversationDeletionUndo.Offer,
    refresh: suspend () -> Boolean,
) {
    if (isClosed) return
    undo.clear(offer.conversationId)
    val target = gateway?.takeIf { undo.isCurrent(offer) }
    if (target == null) {
        roster.report("Can't undo: the chat backend changed since it was deleted.")
        return
    }
    scope.launch {
        runCatchingCancellable {
            target.restoreDeletedConversation(offer.conversationId.value, offer.wasArchived)
            if (!undo.isCurrent(offer) || gateway !== target) return@runCatchingCancellable
            roster.putBack(offer)
            refresh()
        }.onFailure { roster.report(it.chatFailureMessage("Restore failed")) }
    }
}
