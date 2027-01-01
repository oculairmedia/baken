package ca.oculair.baken.data.backend

import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId

/** Session-local listing operations consumed by the cached all-conversations repository. */
interface ConversationListing {
    /** Whether an already listed agent has another page. */
    val hasMore: Boolean

    /** Evict committed removals from retained pages; a later host read can return the same IDs. */
    suspend fun discard(ids: Set<ConversationId>)

    /** Refreshes visible recents and requested agent pages, publishing recents before agent reads. */
    suspend fun refresh(roster: List<Agent>, pins: Set<AgentId>, publish: (List<Conversation>) -> Unit): List<Conversation>

    /**
     * Re-reads only the bounded visible recents after a reconnect, never an agent's page and never the roster.
     * A host without recents keeps its per-agent reads for an explicit [refresh] only.
     */
    suspend fun reconnect(): List<Conversation>

    /** Reconciles changed conversation identities against the visible roster. */
    suspend fun changed(dirty: Map<ConversationId, AgentId?>, roster: List<Agent>): List<Conversation>

    /** Records rows already read individually without listing their agents again. */
    suspend fun record(rows: List<Conversation>, roster: List<Agent>): List<Conversation>

    /** Reads another page for an agent, or all agents already listed when null. */
    suspend fun loadMore(agent: AgentId? = null): List<Conversation>
}

/** Creates a fresh listing over the repository's existing session read paths. */
fun interface ConversationListingFactory {
    /** Adapts agent pages, visible recents and individual conversation reads without choosing a transport. */
    fun create(
        listAgent: suspend (AgentId, ConversationId?, Int) -> List<Conversation>,
        listRecents: suspend (Int, ConversationId?) -> List<Conversation>,
        getConversation: suspend (ConversationId) -> Conversation,
    ): ConversationListing
}
