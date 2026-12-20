package ca.oculair.baken.data.chat.conversations.listing

import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.timeline.TimelineTransportHttpException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * letta-mobile-ca0qw: the shared list a chat host (the desktop) drives costs O(1) reads per open and reconnect,
 * never one read per roster agent; an agent is read only when focused, a pin only by id.
 */
class SessionConversationListTest {
    private companion object {
        const val ROSTER_SIZE = 136
        const val RECONNECTS = 5
        const val RECENTS = 30
        const val NO_INDEX = "capability_unavailable: visible_only requires local agent visibility"

        fun stamp(n: Int): String = "2026-11-14T${(n / 60).toString().padStart(2, '0')}:${(n % 60).toString().padStart(2, '0')}:00Z"
    }

    private val roster = List(ROSTER_SIZE) { Agent(AgentId("agent-$it"), name = "Agent $it") }

    /** One conversation per agent, newest first; counts every recents read, agent page and single read. */
    private class Store(var servesRecents: Boolean = true) : ChatConversationStore {
        val rows = List(ROSTER_SIZE) {
            Conversation(ConversationId("conv-$it"), AgentId("agent-$it"), summary = "Chat $it", lastMessageAt = stamp(ROSTER_SIZE - it))
        }
        var recents = 0
        val agentPages = mutableListOf<AgentId>()
        val gets = mutableListOf<ConversationId>()

        fun reset() {
            recents = 0
            agentPages.clear()
            gets.clear()
        }

        override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> {
            agentPages += page.agent
            return rows.filter { it.agentId == page.agent }.take(page.limit)
        }

        override suspend fun listRecentConversations(limit: Int, after: ConversationId?): List<Conversation> {
            recents++
            if (!servesRecents) throw TimelineTransportHttpException(502, NO_INDEX)
            return rows.take(limit)
        }

        override suspend fun getConversation(id: ConversationId): Conversation {
            gets += id
            return rows.first { it.id == id }
        }
    }

    @Test
    fun opensAndReconnectsReadOnlyTheRecentsPage() = runTest {
        val store = Store()
        val list = SessionConversationList<Store>({ roster })

        val opened = list.open(store)
        assertEquals(1 to 0, store.recents to store.agentPages.size, "an open reads one recents page")
        store.reset()
        repeat(RECONNECTS) { list.open(store, reconnect = true) }

        assertEquals(RECONNECTS to 0, store.recents to store.agentPages.size, "per-agent reads: ${store.agentPages.size}")
        assertEquals(RECENTS, opened.rows.size)
        assertEquals(roster, opened.roster)
    }

    @Test
    fun focusReadsOnlyThatAgentAndPinsAreReadById() = runTest {
        val store = Store()
        val list = SessionConversationList<Store>({ roster }) { setOf("conv-120") }

        val opened = list.open(store)
        assertEquals(listOf(ConversationId("conv-120")), store.gets, "a pin outside the page is read by id")
        assertTrue(opened.rows.any { it.id.value == "conv-120" })
        store.reset()

        val focused = list.focus(store, AgentId("agent-100"))
        list.open(store, reconnect = true)

        assertEquals(listOf(AgentId("agent-100")), store.agentPages, "focus reads its agent; a reconnect reads none")
        assertTrue(focused.rows.any { it.id.value == "conv-100" })
    }

    @Test
    fun aHostWithoutRecentsIsSweptOnlyByAnExplicitOpen() = runTest {
        val store = Store(servesRecents = false)
        val list = SessionConversationList<Store>({ roster })

        list.open(store)
        assertEquals(ROSTER_SIZE, store.agentPages.size, "the explicit open of a legacy host reads each agent once")
        store.reset()
        repeat(RECONNECTS) { list.open(store, reconnect = true) }

        assertEquals(RECONNECTS to 0, store.recents to store.agentPages.size, "a legacy host's reconnects only probe recents")
    }

    @Test
    fun aNewSourceOpensFreshOnItsFirstReconnect() = runTest {
        val first = Store()
        val second = Store()
        val list = SessionConversationList<Store>({ roster })
        list.open(first)

        val rows = list.open(second, reconnect = true).rows

        assertEquals(1 to 0, second.recents to second.agentPages.size)
        assertEquals(RECENTS, rows.size)
    }

    @Test
    fun aHeldRowStaysListedOutsideTheRecentsPage() = runTest {
        val store = Store()
        val list = SessionConversationList<Store>({ roster })
        list.open(store)
        val made = Conversation(ConversationId("conv-new"), AgentId("agent-135"), summary = "New")

        list.hold(store, listOf(made))
        val rows = list.open(store, reconnect = true).rows

        assertTrue(rows.any { it.id == made.id }, "a chat this window made survives a recents-only reconnect")
    }
}
