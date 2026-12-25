package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The chat an agent resumes to. A held answer returns at once and the list refreshes in [background]; without either,
 * the list is read first. [accepted] is false once the person has moved on, so a late answer changes nothing.
 */
internal suspend fun IConversationRepository.resumeFocus(
    owner: ca.oculair.baken.data.shell.ShellWorkspaceState,
    agent: AgentId,
    maxAgeMs: Long,
    background: CoroutineScope?,
    accepted: () -> Boolean,
): ConversationId? {
    val cached = selectCachedFocus(owner, agent)
    if (cached == null || background == null) {
        refreshConversationsIfStale(agent, maxAgeMs)
        return if (accepted()) selectCachedFocus(owner, agent) else null
    }
    background.launch { if (accepted()) runCatchingCancellable { refreshConversationsIfStale(agent, maxAgeMs) } }
    return cached
}

/** The chat to resume from the list this device already holds; null when it holds none. */
private fun IConversationRepository.selectCachedFocus(
    owner: ca.oculair.baken.data.shell.ShellWorkspaceState,
    agent: AgentId,
): ConversationId? {
    val held = getCachedConversations(agent).filter { it.agentId == agent && it.archived != true }
    return owner.resolveAgentChat(agent, held.map {
        ca.oculair.baken.data.shell.ShellConversationRef(
            it.id, it.agentId, it.lastMessageAt ?: it.updatedAt ?: it.createdAt.orEmpty(), tags = it.tags,
        )
    })
}
