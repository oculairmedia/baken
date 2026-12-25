package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.shell.CurrentFocusRequest
import ca.oculair.baken.data.shell.ShellConversationRef
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Finds the chat an agent resumes to: from the list this device holds when it can, else after reading the list. */
internal class CachedFocus(
    private val owner: ShellWorkspaceState,
    private val request: CurrentFocusRequest,
    private val conversations: IConversationRepository,
    private val maxAgeMs: Long,
) {
    /** A held answer returns at once and the list refreshes in [background]; without either, the list is read first. */
    suspend fun resume(agent: AgentId, background: CoroutineScope?): ConversationId? {
        val cached = select(agent)
        if (cached == null || background == null) return resumeAfterRefresh(agent)
        background.launch { if (owner.accepts(request)) runCatchingCancellable { refresh(agent) } }
        return cached
    }

    private suspend fun resumeAfterRefresh(agent: AgentId): ConversationId? {
        refresh(agent)
        return if (owner.accepts(request)) select(agent) else null
    }

    private suspend fun refresh(agent: AgentId) {
        conversations.refreshConversationsIfStale(agent, maxAgeMs)
    }

    private fun select(agent: AgentId): ConversationId? {
        val held = conversations.getCachedConversations(agent).filter { it.agentId == agent && it.archived != true }
        return owner.resolveAgentChat(agent, held.map {
            ShellConversationRef(it.id, it.agentId, it.lastMessageAt ?: it.updatedAt ?: it.createdAt.orEmpty(), tags = it.tags)
        })
    }
}
