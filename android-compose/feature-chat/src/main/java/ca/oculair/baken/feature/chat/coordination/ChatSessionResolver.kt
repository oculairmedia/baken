package ca.oculair.baken.feature.chat.coordination
import ca.oculair.baken.data.shell.ShellConversationRef
import ca.oculair.baken.data.chat.runtime.SharedChatSessionResolver
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.timeline.TimelineConversationAttributionCapture
import ca.oculair.baken.data.timeline.TimelineConversationSelectionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
/** Android lifecycle adapter to the shared session resolver and focus owner. */
internal class ChatSessionResolver(
    agentRepository: IAgentRepository,
    private val conversationRepository: IConversationRepository,
    private val backgroundRefreshScope: CoroutineScope? = null,
) {
    private val delegate = SharedChatSessionResolver(
        agentRepository = agentRepository,
        conversationRepository = conversationRepository,
        backgroundRefreshScope = backgroundRefreshScope,
    )
    fun cachedAgentName(agentId: String): String? = delegate.cachedAgentName(agentId)
    fun observeCachedAgentName(agentId: String): Flow<String> =
        delegate.observeCachedAgentName(agentId)
    suspend fun resolveMostRecentConversation(
        agentId: String,
        maxAgeMs: Long,
    ): String? = delegate.resolveMostRecentConversation(agentId, maxAgeMs)
    /** Bind Android loading to the shared owner's resume policy, never the resolver's fallback. */
    suspend fun resolveFocus(
        owner: ca.oculair.baken.data.shell.ShellWorkspaceState,
        request: ca.oculair.baken.data.shell.CurrentFocusRequest,
        maxAge: kotlin.time.Duration,
        repository: IConversationRepository? = null,
    ): ca.oculair.baken.data.model.ConversationId? {
        val conversations = repository ?: conversationRepository
        if (!owner.accepts(request)) return null
        val agent = request.requestedAgent ?: return null
        return when (request.mode) {
            ca.oculair.baken.data.shell.CurrentFocusChatMode.Exact -> request.exactConversation
            ca.oculair.baken.data.shell.CurrentFocusChatMode.New -> null
            ca.oculair.baken.data.shell.CurrentFocusChatMode.Resume -> {
                val cached = selectCachedFocus(owner, agent, conversations)
                val scope = backgroundRefreshScope
                if (cached != null && scope != null) {
                    scope.launch {
                        if (owner.accepts(request)) {
                            runCatching { conversations.refreshConversationsIfStale(agent, maxAge.inWholeMilliseconds) }
                        }
                    }
                    cached
                } else {
                    conversations.refreshConversationsIfStale(agent, maxAge.inWholeMilliseconds)
                    if (!owner.accepts(request)) return null
                    selectCachedFocus(owner, agent, conversations)
                }
            }
        }
    }
    private fun selectCachedFocus(
        owner: ca.oculair.baken.data.shell.ShellWorkspaceState,
        agent: ca.oculair.baken.data.model.AgentId,
        repository: IConversationRepository,
    ): ca.oculair.baken.data.model.ConversationId? {
        val candidates = repository.getCachedConversations(agent).filter { it.agentId == agent && it.archived != true }
        return owner.resolveAgentChat(agent, candidates.map {
            ShellConversationRef(it.id, it.agentId, it.lastMessageAt ?: it.updatedAt ?: it.createdAt.orEmpty(), tags = it.tags)
        })
    }

    suspend fun resolveMostRecentConversationWithProvenance(
        agentId: String,
        maxAgeMs: Long,
        parentAgentId: String? = null,
    ): SharedChatSessionResolver.ConversationSelection =
        delegate.resolveMostRecentConversationWithProvenance(agentId, maxAgeMs, parentAgentId)
    fun captureAttribution(
        request: SharedChatSessionResolver.AttributionRequest,
    ): TimelineConversationAttributionCapture = delegate.captureAttribution(request)
    fun captureAttribution(
        requestedAgentId: String,
        selectedConversationId: String?,
        selectionMode: TimelineConversationSelectionMode,
        parentAgentId: String? = null,
    ): TimelineConversationAttributionCapture = delegate.captureAttribution(
        requestedAgentId = requestedAgentId,
        selectedConversationId = selectedConversationId,
        selectionMode = selectionMode,
        parentAgentId = parentAgentId,
    )
}
