package ca.oculair.baken.data.chat.conversations.listing

import ca.oculair.baken.data.backend.ConversationListing
import ca.oculair.baken.data.backend.ConversationListingFactory
import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.chat.runtime.agentConversationReader
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ConversationRecency
import ca.oculair.baken.data.model.HiddenListFilter
import ca.oculair.baken.data.model.visibleConversationsInLists
import ca.oculair.baken.data.model.visibleInLists
import ca.oculair.baken.util.AgentConversationFleet
import ca.oculair.baken.util.AgentConversationFleetPaging
import ca.oculair.baken.util.READ_THROUGH_PAGES
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.runCatchingCancellable
import ca.oculair.baken.data.timeline.TimelineTransportHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Adapts the repository's existing read paths to the shared listing without coupling packages. */
private class RepositoryConversationStore(
    private val listAgent: suspend (AgentConversationPage) -> List<Conversation>,
    private val listRecents: suspend (Int, ConversationId?) -> List<Conversation>,
    private val getConversation: suspend (ConversationId) -> Conversation,
) : ChatConversationStore {
    override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> = listAgent(page)

    override suspend fun listRecentConversations(limit: Int, after: ConversationId?): List<Conversation> =
        listRecents(limit, after)

    override suspend fun getConversation(id: ConversationId): Conversation = getConversation.invoke(id)
}

/** What one ask for the host's visible recents answered. */
private sealed interface RecentsRead {
    data class Rows(val rows: List<Conversation>) : RecentsRead

    /** The host cannot serve visible recents; [reason] is its own words. */
    data class Unsupported(val reason: String?) : RecentsRead
}

/**
 * The host's answers that mean it has no visible recents at all (`ConversationAdminHandlers`: no local agent
 * visibility index, or more conversations than it holds). Every other `capability_unavailable` of
 * `conversation.list` (`NativeAdminSupport`: no App Server yet, breaker open for 60 s, 15 s read timeout) is
 * transient and says nothing about recents.
 */
private val NO_RECENTS_ANSWERS = listOf("visible_only requires local agent visibility", "visible_only supports at most")

private fun TimelineTransportHttpException.refusesRecentsForGood(): Boolean =
    message.orEmpty().let { text -> NO_RECENTS_ANSWERS.any(text::contains) }

/**
 * One ask for the host's visible recents. Only a host that cannot serve them at all ([NO_RECENTS_ANSWERS], or
 * one that ignored the opt-in) is [RecentsRead.Unsupported]; any other failure, a transient
 * `capability_unavailable` (the App Server's breaker or timeout) included, is rethrown and leaves the
 * listing as it was, so one bad answer never turns every later read into a per-agent roster sweep.
 */
private suspend fun ChatConversationStore.readRecents(): RecentsRead = try {
    RecentsRead.Rows(listRecentConversations())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (unsupported: UnsupportedOperationException) {
    RecentsRead.Unsupported(unsupported.message)
} catch (failure: TimelineTransportHttpException) {
    if (!failure.refusesRecentsForGood()) {
        Telemetry.event(
            "Conversations", "list.recents_unavailable", "reason" attr failure.message.orEmpty(),
            level = Telemetry.Level.WARN,
        )
        throw failure
    }
    RecentsRead.Unsupported(failure.message)
}

/**
 * Session-local recents plus explicitly requested agent pages; a host that answers it cannot serve recents is
 * read agent by agent instead, and asked again on the next refresh so that a host which gains recents stops
 * costing one read per agent. Every conversation list (web and desktop timelines, Android's fleet list) reads
 * through this one listing.
 */
internal class RecentConversationListing(
    private val gateway: ChatConversationStore,
    /** How a host without visible recents is read agent by agent; the caller keeps its own legacy paging. */
    legacyPaging: AgentConversationFleetPaging = AgentConversationFleetPaging(eagerPagesPerAgent = READ_THROUGH_PAGES),
) : ConversationListing {
    private val mutex = Mutex()
    private val fleet = AgentConversationFleet(gateway.agentConversationReader())
    private val legacy = AgentConversationFleet(gateway.agentConversationReader(), legacyPaging)
    private var after: ConversationId? = null
    private var extended = false
    private var recents: List<Conversation> = emptyList()
    private var knownHiddenAgents: Set<AgentId> = emptySet()
    private var knownVisibleAgents: Set<AgentId> = emptySet()
    var searchFailures: Map<AgentId, Throwable> = emptyMap()
        private set
    var legacyMode: Boolean = false
        private set

    /** Whether the last [refresh] published a bounded visible recents page, which is not the whole row set. */
    var recentPagePublished: Boolean = false
        private set

    val conversations: List<Conversation>
        get() = if (legacyMode) legacy.conversations else (recents + fleet.conversations)
            .distinctBy { it.id }.sortedWith(ConversationRecency.newestFirst)

    val authoritativeAgents: Set<AgentId> get() = if (legacyMode) emptySet() else fleet.authoritativeAgents

    fun hasMore(agent: AgentId): Boolean = !legacyMode && fleet.hasMore(agent)

    /** Only an empty visible page proves exhaustion. */
    override val hasMore: Boolean get() = if (legacyMode) legacy.hasMore else after != null

    /**
     * Rows already re-read one by one (a push's `conversation.get`), folded in without listing any
     * agent: a loaded agent's row joins its pages, any other visible row joins the recents.
     */
    override suspend fun record(rows: List<Conversation>, roster: List<Agent>): List<Conversation> = mutex.withLock {
        for (row in rows) {
            when {
                legacyMode -> legacy.record(row)
                row.agentId in fleet.loadedAgents -> fleet.record(row)
                else -> mergeRecent(row, roster)
            }
        }
        conversations
    }

    override suspend fun discard(ids: Set<ConversationId>) = mutex.withLock {
        recents = recents.filterNot { it.id in ids }
        fleet.discard(ids)
        legacy.discard(ids)
    }

    override suspend fun refresh(roster: List<Agent>, pins: Set<AgentId>, publish: (List<Conversation>) -> Unit) = mutex.withLock {
        knownHiddenAgents = knownHiddenAgents + hiddenAgentsIn(roster)
        // Probed on every refresh, never only until the first refusal: a host that once answered Unsupported
        // and serves recents now would otherwise stay in the per-agent fallback for the life of the session,
        // listing one agent per roster entry on every refresh.
        refreshRecents()
        if (legacyMode) {
            legacy.refresh(roster)
        } else {
            // Reported before the pins read, so the bounded page stands on its own: the pin read below can fail
            // and publish nothing else.
            recentPagePublished = true
            publish(conversations)
            val visible = roster.visibleInLists().mapTo(mutableSetOf()) { it.id }
            fleet.refreshAgents((fleet.loadedAgents + pins).intersect(visible))
            // Agent pages are authoritative for those owners; do not retain their stale recents rows.
            recents = recents.filterNot { it.agentId in fleet.loadedAgents }
        }
        conversations
    }

    /**
     * One read of the host's recents. A page replaces them and leaves [legacyMode], since the host can serve one;
     * an answer that it cannot leaves the listing reading agents one page each.
     */
    private suspend fun refreshRecents() {
        when (val read = gateway.readRecents()) {
            is RecentsRead.Rows -> takeRecents(read.rows)
            is RecentsRead.Unsupported -> {
                legacyMode = true
                Telemetry.event("Conversations", "list.legacy_fallback", "reason" attr read.reason.orEmpty())
            }
        }
    }

    /** The host answered with a page: it replaces the recents, and a loaded agent's own pages stay authoritative. */
    private suspend fun takeRecents(rows: List<Conversation>, append: Boolean = false) {
        if (append) extended = true
        if (append || !extended) after = rows.lastOrNull()?.id
        val retained = if (extended) recents else emptyList()
        legacyMode = false
        knownVisibleAgents = (rows + retained)
            .filterNot { HiddenListFilter.isHidden(it) || it.archived == true }
            .mapTo(mutableSetOf()) { it.agentId }
        val (owned, others) = rows.partition { it.agentId in fleet.loadedAgents }
        owned.forEach { fleet.record(it) }
        recents = (others + retained).distinctBy { it.id }
            .filterNot { it.archived == true || it.agentId in knownHiddenAgents }
            .visibleConversationsInLists(knownVisibleAgents)
    }

    /**
     * A reconnect re-reads the one bounded recents page, never an agent: pushes sent while offline are lost, and
     * the recents page is what shows them. Agents the person opened or pinned are read when the list is next
     * opened ([refresh]). A host that lost its recents keeps what it listed; the next [refresh] finds out.
     */
    override suspend fun reconnect(): List<Conversation> = mutex.withLock {
        when (val read = gateway.readRecents()) {
            is RecentsRead.Rows -> takeRecents(read.rows)
            // A host that lost its recents is found out by the next explicit refresh; a reconnect never empties the list.
            is RecentsRead.Unsupported ->
                Telemetry.event("Conversations", "list.reconnect_without_recents", "reason" attr read.reason.orEmpty())
        }
        conversations
    }

    suspend fun rosterChanged(roster: List<Agent>): List<Conversation> = mutex.withLock {
        val visible = roster.visibleInLists().mapTo(mutableSetOf()) { it.id }
        val hidden = hiddenAgentsIn(roster)
        val restored = knownHiddenAgents.intersect(visible)
        // An arriving directory is not demand to read every agent; only visibility restoration is.
        fleet.retainAgents(fleet.loadedAgents - hidden)
        recents = recents.filterNot { it.agentId in hidden }
        fleet.refreshAgents(restored)
        recents = recents.filterNot { it.agentId in restored }
        knownHiddenAgents = (knownHiddenAgents + hidden) - restored
        knownVisibleAgents = knownVisibleAgents - hidden
        conversations
    }

    suspend fun focus(agent: AgentId): List<Conversation> = mutex.withLock {
        if (!legacyMode && agent !in fleet.loadedAgents) {
            fleet.refreshAgents(setOf(agent))
            recents = recents.filterNot { it.agentId == agent }
        }
        conversations
    }

    /** The next page of just [agent], or of every listed agent that has one; never reads an unlisted agent. */
    override suspend fun loadMore(agent: AgentId?): List<Conversation> = mutex.withLock {
        when {
            agent != null -> if (!legacyMode) fleet.loadMore(agent)
            legacyMode -> legacy.loadMore()
            else -> after?.let { cursor ->
                val page = gateway.listRecentConversations(after = cursor)
                takeRecents(page, append = true)
                if (after == cursor) after = null
            }
        }
        conversations
    }

    /** Search is the explicit user demand that permits reading previously unvisited agents. */
    suspend fun search(roster: List<Agent>, agent: AgentId?): List<Conversation> = mutex.withLock {
        searchFailures = emptyMap()
        if (!legacyMode) {
            val agents = roster.visibleInLists().map { it.id }.filter { agent == null || it == agent }
            searchFailures = fleet.readSearchAgents(agents)
            if (searchFailures.size == agents.size) searchFailures.values.firstOrNull()?.let { throw it }
            recents = recents.filterNot { it.agentId in fleet.loadedAgents }
        }
        conversations
    }

    override suspend fun changed(dirty: Map<ConversationId, AgentId?>, roster: List<Agent>): List<Conversation> = mutex.withLock {
        if (legacyMode) return@withLock legacy.refreshForInvalidations(dirty, { roster }) {
            gateway.getConversation(it.value)
        }.first
        val refresh = mutableSetOf<AgentId>()
        for ((id, hintedOwner) in dirty) {
            val owner = hintedOwner ?: conversations.firstOrNull { it.id == id }?.agentId
            dirtyRowRefreshTarget(id, owner, roster)?.let { refresh += it }
        }
        fleet.refreshAgents(refresh)
        recents = recents.filterNot { it.agentId in refresh }
        conversations
    }

    /**
     * Re-reads one dirty row and returns the loaded agent to refresh for it, or null when it joined the recents.
     * A loaded owner's row may be in a cached older page, outside the refreshed first page, so it is recorded;
     * an unloaded owner may have loaded meanwhile, else its row joins the recents.
     */
    private suspend fun dirtyRowRefreshTarget(id: ConversationId, owner: AgentId?, roster: List<Agent>): AgentId? {
        val row = gateway.getConversation(id.value)
        val ownerLoaded = owner != null && owner in fleet.loadedAgents
        val rowLoaded = row.agentId in fleet.loadedAgents
        if (ownerLoaded && rowLoaded) fleet.record(row)
        return when {
            ownerLoaded -> owner
            rowLoaded -> row.agentId
            else -> {
                mergeRecent(row, roster)
                null
            }
        }
    }

    /**
     * A row of an unloaded agent replaces its recents entry using the shared visibility rule
     * ([visibleConversationsInLists]), preserving hidden-owner and archive exclusions.
     */
    private fun mergeRecent(row: Conversation, roster: List<Agent>) {
        val excluded = row.archived == true || isHiddenOwner(row.agentId, roster)
        if (!excluded && !HiddenListFilter.isHidden(row)) {
            knownVisibleAgents = knownVisibleAgents + row.agentId
        }
        val otherRecents = recents.filterNot { it.id == row.id }
        val candidate = if (excluded) emptyList() else listOf(row)
        recents = (candidate + otherRecents)
            .sortedWith(ConversationRecency.newestFirst)
            .visibleConversationsInLists(knownVisibleAgents)

    }
}

private suspend fun AgentConversationFleet.readSearchAgents(agents: List<AgentId>): Map<AgentId, Throwable> {
    val failures = mutableMapOf<AgentId, Throwable>()
    for (id in agents) {
        runCatchingCancellable { readAllAgentPages(id) }.onFailure { failure ->
            failures[id] = failure
            Telemetry.event(
                "Conversations", "list.agent_read_failed", "agentId" attr id.value, "reason" attr failure.message,
            )
        }
    }
    return failures
}

private suspend fun AgentConversationFleet.readAllAgentPages(id: AgentId) {
    if (id !in loadedAgents) refreshAgents(setOf(id))
    while (hasMore(id)) loadMore(id)
}

private fun hiddenAgentsIn(roster: List<Agent>): Set<AgentId> =
    roster.mapTo(mutableSetOf()) { it.id } - roster.visibleInLists().mapTo(mutableSetOf()) { it.id }

private fun isHiddenOwner(owner: AgentId, roster: List<Agent>): Boolean {
    val known = roster.firstOrNull { it.id == owner } ?: return false
    return listOf(known).visibleInLists().isEmpty()
}

/** The shared listing with the cached repository's existing one-page-per-agent legacy policy. */
fun repositoryConversationListingFactory(): ConversationListingFactory = ConversationListingFactory {
        listAgent, listRecents, getConversation ->
    RecentConversationListing(
        RepositoryConversationStore(
            listAgent = { page -> listAgent(page.agent, page.after, page.limit) },
            listRecents = listRecents,
            getConversation = getConversation,
        ),
        AgentConversationFleetPaging(),
    )
}
