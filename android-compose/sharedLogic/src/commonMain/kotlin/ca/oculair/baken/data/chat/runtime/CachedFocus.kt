package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.repository.api.IConversationRepository

/** The chat an agent resumes to, chosen from the list this device already holds; null when it holds none. */
internal fun selectCachedFocus(
    owner: ca.oculair.baken.data.shell.ShellWorkspaceState,
    agent: ca.oculair.baken.data.model.AgentId,
    repository: IConversationRepository,
): ca.oculair.baken.data.model.ConversationId? {
    val candidates = repository.getCachedConversations(agent).filter { it.agentId == agent && it.archived != true }
    return owner.resolveAgentChat(agent, candidates.map {
        ca.oculair.baken.data.shell.ShellConversationRef(
            it.id, it.agentId, it.lastMessageAt ?: it.updatedAt ?: it.createdAt.orEmpty(), tags = it.tags,
        )
    })
}
