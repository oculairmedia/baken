package ca.oculair.baken.data.chat.conversations.listing

import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ConversationRecency
import ca.oculair.baken.data.model.visibleConversationsInLists
import ca.oculair.baken.util.READ_THROUGH_PAGES
import ca.oculair.baken.util.runCatchingCancellable

/** What one read of a [SessionConversationList] listed, and the roster that names its rows' agents. */
data class ListedConversations(val rows: List<Conversation>, val roster: List<Agent>)

/**
 * A chat host's conversation list over its session's store, read through the same bounded listing the timeline
 * owner and Android's repository use: an open reads one visible recents page plus the agents
 * already listed, a reconnect re-reads only that page, a push re-reads only the rows it names, and an agent is
 * listed only when it is focused. No read lists every roster agent, except an explicit open of a host that cannot
 * serve visible recents. One listing per source: a new source (a rebuilt gateway) starts a fresh listing, and a
 * source that never opened opens on its first reconnect.
 */
class SessionConversationList<S : ChatConversationStore>(
    /** The agents whose conversations may be listed (visibility, and every agent of a host without recents). */
    private val roster: suspend () -> List<Agent>,
    /** Pinned conversation ids (as `PinnedConversations` keeps them), each read by id on an open. */
    private val pinned: () -> Set<String> = { emptySet() },
) {
    private var current: Pair<S, RecentConversationListing>? = null
    private var opened = false
    private var listedRoster: List<Agent> = emptyList()

    /** Pinned conversations outside the listed pages, read one by one on each open, so a pin never lists its agent. */
    private var pinnedRows: List<Conversation> = emptyList()

    /** Conversations this window made or opened, kept listed while the recents page does not carry them. */
    private var heldRows: List<Conversation> = emptyList()

    // A synchronous delete can race a suspended read. Hide it until the next serialized eviction.
    private val pendingRemoval = mutableSetOf<ConversationId>()

    /** Agents already read through on focus; a later focus of one reads nothing. */
    private val readThrough = mutableSetOf<AgentId>()

    private fun listingFor(source: S): RecentConversationListing = current?.takeIf { it.first === source }?.second
        ?: RecentConversationListing(source).also {
            current = source to it
            opened = false
            listedRoster = emptyList()
            pinnedRows = emptyList()
            heldRows = emptyList()
            pendingRemoval.clear()
            readThrough.clear()
        }

    /**
     * An explicit open (the first load, a re-list after this window's own write), reading pinned rows by id; a
     * [reconnect] re-reads only the bounded recents page and never an agent, unless this source never opened.
     */
    suspend fun open(source: S, reconnect: Boolean = false): ListedConversations {
        if (reconnect && opened && current?.first === source) return listed(prepared(source).reconnect())
        val listing = prepared(source)
        val agents = roster()
        val rows = listing.refresh(agents, emptySet()) {}
        val pinnedIds = pinned().mapTo(mutableSetOf(), ::ConversationId)
        // Pins the page carries are kept as listed, so a later recents-only reconnect that drops them keeps them.
        val pins = rows.filter { it.id in pinnedIds } + (pinnedIds - rows.mapTo(mutableSetOf()) { it.id })
            .mapNotNull { id -> runCatchingCancellable { source.getConversation(id) }.getOrNull() }
            .visibleConversationsInLists()
        // A source replaced while this read was suspended keeps its own state: the stale caller gets only its rows.
        if (current?.first !== source) return ListedConversations((rows + pins).distinctBy { it.id }.newestFirst(), agents)
        listedRoster = agents
        opened = true
        pinnedRows = pins
        return listed(rows)
    }

    /** Conversations another client changed: each is re-read alone, and only an already listed owner is re-listed. */
    suspend fun changed(source: S, dirty: Map<ConversationId, AgentId?>): ListedConversations =
        listed(prepared(source).changed(dirty, listedRoster))

    /**
     * The one agent the person focused, read through once per source (at most [READ_THROUGH_PAGES] pages, as the
     * desktop list has no "load more"); every other agent stays unread.
     */
    suspend fun focus(source: S, agent: AgentId): ListedConversations {
        val listing = prepared(source)
        if (agent in readThrough) return listed(listing.conversations)
        var rows = listing.focus(agent)
        var pages = 1
        while (listing.hasMore(agent) && pages++ < READ_THROUGH_PAGES) rows = listing.loadMore(agent)
        if (!listing.legacyMode) readThrough += agent
        return listed(rows)
    }

    /** Keeps [rows] (a chat this window just made or branched) listed through later reads, without reading their agents. */
    fun hold(source: S, rows: List<Conversation>) {
        listingFor(source)
        val ids = rows.mapTo(mutableSetOf()) { it.id }
        heldRows = rows + heldRows.filterNot { it.id in ids }
    }

    /** A conversation deleted for good leaves the held and pinned rows, so no later read lists it again. */
    fun forget(id: ConversationId) {
        pendingRemoval += id
        heldRows = heldRows.filterNot { it.id == id }
        pinnedRows = pinnedRows.filterNot { it.id == id }
    }

    /** Continue the visible index without advancing any agent-specific cursor. */
    suspend fun nextRecent(source: S): ListedConversations? {
        val listing = prepared(source)
        if (!opened) return null
        if (listing.legacyMode || !listing.hasMore) return null
        return listed(listing.loadMore())
    }

    private suspend fun prepared(source: S): RecentConversationListing {
        val listing = listingFor(source)
        if (pendingRemoval.isNotEmpty()) {
            val ids = pendingRemoval.toSet()
            listing.discard(ids)
            if (current?.first === source) pendingRemoval.removeAll(ids)
        }
        return listing
    }

    private fun listed(rows: List<Conversation>): ListedConversations {
        val ids = rows.mapTo(mutableSetOf()) { it.id }
        val extra = (heldRows + pinnedRows).distinctBy { it.id }.filterNot { it.id in ids }
        return ListedConversations((rows + extra).filterNot { it.id in pendingRemoval }.newestFirst(), listedRoster)
    }
}

private fun List<Conversation>.newestFirst(): List<Conversation> = sortedWith(ConversationRecency.newestFirst)
