package ca.oculair.baken.data.chat.conversations.listing

import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ConversationRecency
import ca.oculair.baken.data.model.visibleConversationsInLists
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

    private fun listingFor(source: S): RecentConversationListing = current?.takeIf { it.first === source }?.second
        ?: RecentConversationListing(source).also {
            current = source to it
            opened = false
            listedRoster = emptyList()
            pinnedRows = emptyList()
            heldRows = emptyList()
        }

    /**
     * An explicit open (the first load, a re-list after this window's own write), reading pinned rows by id; a
     * [reconnect] re-reads only the bounded recents page and never an agent, unless this source never opened.
     */
    suspend fun open(source: S, reconnect: Boolean = false): ListedConversations {
        if (reconnect && opened && current?.first === source) return listed(listingFor(source).reconnect())
        val listing = listingFor(source)
        val agents = roster()
        val rows = listing.refresh(agents, emptySet()) {}
        listedRoster = agents
        opened = true
        pinnedRows = pinned().map(::ConversationId).filter { id -> rows.none { it.id == id } }
            .mapNotNull { id -> runCatchingCancellable { source.getConversation(id) }.getOrNull() }
            .visibleConversationsInLists()
        return listed(rows)
    }

    /** Conversations another client changed: each is re-read alone, and only an already listed owner is re-listed. */
    suspend fun changed(source: S, dirty: Map<ConversationId, AgentId?>): ListedConversations =
        listed(listingFor(source).changed(dirty, listedRoster))

    /** The one agent the person focused, read once per source; every other agent stays unread. */
    suspend fun focus(source: S, agent: AgentId): ListedConversations = listed(listingFor(source).focus(agent))

    /** Keeps [rows] (a chat this window just made or branched) listed through later reads, without reading their agents. */
    fun hold(source: S, rows: List<Conversation>) {
        listingFor(source)
        val ids = rows.mapTo(mutableSetOf()) { it.id }
        heldRows = rows + heldRows.filterNot { it.id in ids }
    }

    private fun listed(rows: List<Conversation>): ListedConversations {
        val ids = rows.mapTo(mutableSetOf()) { it.id }
        val extra = (heldRows + pinnedRows).distinctBy { it.id }.filterNot { it.id in ids }
        return ListedConversations((rows + extra).sortedWith(ConversationRecency.newestFirst), listedRoster)
    }
}
