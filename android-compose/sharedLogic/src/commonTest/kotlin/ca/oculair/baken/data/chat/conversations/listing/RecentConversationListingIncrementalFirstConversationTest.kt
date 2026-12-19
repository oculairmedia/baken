package ca.oculair.baken.data.chat.conversations.listing

import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.chat.runtime.ChatConversationStore
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Incremental recents updates apply the same first-conversation rule as full agent loads.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class RecentConversationListingIncrementalFirstConversationTest {

    @Test
    fun incrementalDirtyRowSurfacesFreshAgentFirstAgentStartedConversationWithDerivedTitle() = runTest {
        val freshAgent = AgentId("agent-media-steward")
        val existingAgent = AgentId("agent-meridian")
        val workerAgent = AgentId("agent-worker")
        val existingVisible = conv("conv-existing", existingAgent, "2026-12-19T09:00:00Z").copy(summary = "Home")
        val freshHidden = conv("conv-fresh-hidden", freshAgent, "2026-12-19T10:00:00Z").copy(hidden = true)
        val existingHidden = conv("conv-existing-hidden", existingAgent, "2026-12-19T10:30:00Z").copy(hidden = true)
        val workerHidden = conv("conv-worker-hidden", workerAgent, "2026-12-19T10:45:00Z").copy(
            hidden = true,
            tags = listOf("lane:work"),
        )
        val roster = listOf(
            Agent(id = freshAgent, name = "Media Steward"),
            Agent(id = existingAgent, name = "Meridian"),
            Agent(id = workerAgent, name = "Worker"),
        )
        val store = FakeConversationStore(
            recents = listOf(existingVisible),
            byId = listOf(existingVisible, freshHidden, existingHidden, workerHidden).associateBy { it.id }.toMutableMap(),
        )
        val listing = RecentConversationListing(store)

        listing.refresh(roster, pins = emptySet(), publish = {})
        val updated = listing.record(listOf(freshHidden, existingHidden, workerHidden), roster)
        assertEquals(listOf("conv-fresh-hidden", "conv-existing"), updated.map { it.id.value })
        assertEquals("Started by an agent", updated.first().summary)

        val freshVisible = conv("conv-fresh-visible", freshAgent, "2026-12-19T11:00:00Z").copy(summary = "Owner reply", hidden = false)
        store.byId[freshVisible.id] = freshVisible
        val afterVisible = listing.changed(dirty = mapOf(freshVisible.id to freshAgent), roster = roster)
        assertEquals(listOf("conv-fresh-visible", "conv-existing"), afterVisible.map { it.id.value })
    }

    private fun conv(id: String, agentId: AgentId, lastMessageAt: String) = Conversation(
        id = ConversationId(id),
        agentId = agentId,
        lastMessageAt = lastMessageAt,
    )

    private class FakeConversationStore(
        private val recents: List<Conversation>,
        val byId: MutableMap<ConversationId, Conversation>,
    ) : ChatConversationStore {
        override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> = emptyList()
        override suspend fun listRecentConversations(limit: Int, after: ConversationId?): List<Conversation> = recents
        override suspend fun getConversation(id: ConversationId): Conversation =
            byId[id] ?: error("Missing conversation $id")
    }
}
