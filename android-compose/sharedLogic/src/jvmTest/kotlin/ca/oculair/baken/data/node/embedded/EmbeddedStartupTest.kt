package ca.oculair.baken.data.node.embedded

import ca.oculair.baken.data.chat.conversations.listing.SessionConversationList
import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EmbeddedStartupTest {
    private val roster = listOf(Agent(AgentId("one"), name = "One"))
    private val store = object : ChatConversationStore {
        override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> = error("fan-out")
        override suspend fun listRecentConversations(limit: Int, after: ConversationId?) = emptyList<Conversation>()
        override suspend fun getConversation(id: ConversationId): Conversation = error("unexpected pin")
    }

    private suspend fun openHome(connected: MutableStateFlow<Boolean>) =
        SessionConversationList<ChatConversationStore>(roster = {
            awaitEmbeddedStartup(connected)
            check(connected.value) { "agent.list native command failed" }
            roster
        }).open(store)

    @Test
    fun connectingThenReadyAdmitsFirstRoster() = runTest {
        val connected = MutableStateFlow(false)
        val requests = List(6) {
            async { openHome(connected) }
        }
        advanceTimeBy(4_999L)
        runCurrent()
        assertTrue(requests.none { it.isCompleted })
        connected.value = true
        requests.forEach { assertEquals(roster, it.await().roster) }
        assertEquals(4_999L, testScheduler.currentTime)
    }

    @Test
    fun alreadyReadyAdmitsFirstRosterImmediately() = runTest {
        assertEquals(roster, openHome(MutableStateFlow(true)).roster)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun unavailableServerReleasesCarrierWithinBound() = runTest {
        val failure = runCatching { openHome(MutableStateFlow(false)) }.exceptionOrNull()
        assertEquals("agent.list native command failed", failure?.message)
        assertEquals(5_000L, testScheduler.currentTime)
    }
}
