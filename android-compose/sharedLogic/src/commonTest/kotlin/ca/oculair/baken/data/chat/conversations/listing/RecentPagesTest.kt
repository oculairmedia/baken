package ca.oculair.baken.data.chat.conversations.listing

import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecentPagesTest {
    private class Host(single: Boolean = false) : ChatConversationStore {
        val rows = List(100) {
            Conversation(ConversationId("conv-$it"), AgentId(if (single) "agent-a" else "agent-$it"), summary = "Chat $it")
        }.toMutableList()
        var calls = 0
        var fail = false
        val hidden = mutableSetOf<ConversationId>()

        override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> = error("agent sweep")

        override suspend fun listRecentConversations(limit: Int, after: ConversationId?): List<Conversation> {
            calls++
            check(!fail)
            assertEquals(30, limit)
            val visible = rows.filterNot { it.id in hidden }
            return visible.drop(visible.indexOfFirst { it.id == after } + 1).take(limit)
        }

        override suspend fun getConversation(id: ConversationId): Conversation = rows.single { it.id == id }
    }

    @Test
    fun thirdPageCanBeForgottenAndRestoredById() = runTest {
        val host = Host()
        val session = SessionConversationList<Host>({ emptyList() })
        session.open(host)
        session.nextRecent(host)
        val old = host.rows[75]
        assertTrue(old in checkNotNull(session.nextRecent(host)).rows)
        host.hidden += old.id
        session.forget(old.id)
        assertFalse(old in session.open(host).rows)
        host.hidden -= old.id
        assertTrue(old in session.changed(host, mapOf(old.id to old.agentId)).rows)
        assertTrue(old in session.open(host).rows)
    }

    @Test
    fun anotherClientRestoresADeletedRowInTheHead() = runTest {
        val host = Host()
        val session = SessionConversationList<Host>({ emptyList() })
        val old = session.open(host).rows.first()
        session.forget(old.id)
        host.hidden += old.id
        assertFalse(old in session.open(host).rows)
        host.hidden -= old.id
        assertTrue(old in session.open(host).rows)
    }

    @Test
    fun movingOrLosingTheCursorStillReachesTheEnd() = runTest {
        for (removed in listOf(true, false)) {
            val host = Host()
            val list = RecentConversationListing(host)
            list.refresh(emptyList(), emptySet()) {}
            list.loadMore(null)
            val cursor = host.rows.removeAt(59)
            if (!removed) host.rows.add(0, cursor)
            repeat(6) { list.loadMore(null) }
            assertFalse(list.hasMore)
            assertTrue(list.conversations.containsAll(host.rows))
            assertEquals(list.conversations.size, list.conversations.distinctBy { it.id }.size)
        }
    }

    @Test
    fun oldestOpensAcrossAgents() = runTest {
        val host = Host()
        assertEquals(host.rows.last(), browse(host))
    }

    @Test
    fun oldestOpensWithinAgent() = runTest {
        val host = Host(single = true)
        assertEquals(host.rows.last(), browse(host))
    }

    private suspend fun browse(host: Host): Conversation {
        val list = RecentConversationListing(host)
        list.refresh(emptyList(), emptySet()) {}
        assertEquals(1, host.calls)
        assertEquals(30, list.conversations.size)
        list.loadMore(null)
        list.refresh(emptyList(), emptySet()) {}
        assertEquals(60, list.conversations.size)
        assertEquals(3, host.calls)
        repeat(5) { list.loadMore(null) }
        assertFalse(list.hasMore)
        assertEquals(6, host.calls)
        assertEquals(100, list.conversations.size)
        val oldest = list.conversations.single { it.id == host.rows.last().id }
        return host.getConversation(oldest.id)
    }

    @Test
    fun retryAfterPromotionAndHiddenPage() = runTest {
        val host = Host()
        val list = RecentConversationListing(host)
        val first = list.refresh(emptyList(), emptySet()) {}
        host.hidden += host.rows.slice(30 until 60).map { it.id }
        val promoted = host.rows.removeAt(85)
        host.rows.add(0, promoted)
        list.changed(mapOf(promoted.id to promoted.agentId), emptyList())
        host.fail = true
        assertFailsWith<IllegalStateException> { list.loadMore(null) }
        assertTrue(list.conversations.containsAll(first))
        host.fail = false
        repeat(3) { list.loadMore(null) }
        assertEquals(70, list.conversations.size)
        assertEquals(host.rows.filterNot { it.id in host.hidden }.toSet(), list.conversations.toSet())
        assertFalse(list.hasMore)
    }
}
