package ca.oculair.baken.data.model

import kotlinx.collections.immutable.persistentListOf
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * letta-mobile-fxoew.6: hidden subagent agents and conversations stay out of
 * user-facing lists.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class HiddenListFilterTest {
    private fun agent(id: String, hidden: Boolean?, vararg tags: String) =
        Agent(id = AgentId(id), name = id, hidden = hidden, tags = persistentListOf(*tags))

    private fun conversation(
        id: String,
        hidden: Boolean?,
        agentId: String = "agent-1",
        summary: String? = null,
        tags: List<String> = emptyList(),
        conversationClass: ConversationClass? = null,
        archived: Boolean? = null,
    ) = Conversation(
        id = ConversationId(id),
        agentId = AgentId(agentId),
        summary = summary,
        hidden = hidden,
        tags = tags,
        conversationClass = conversationClass,
        archived = archived,
    )

    @Test
    fun hiddenConversationIsExcludedFromTheList() {
        val list = listOf(conversation("conv-visible", null), conversation("conv-hidden", true), conversation("conv-shown", false))
        assertEquals(listOf("conv-visible", "conv-shown"), list.visibleConversationsInLists().map { it.id.value })
    }

    @Test
    fun freshAgentFirstAgentStartedConversationIsVisibleWithDerivedTitle() {
        val fresh = conversation(
            id = "local-conv-first",
            hidden = true,
            agentId = "agent-media-steward",
            summary = null,
        )
        val listed = listOf(fresh).visibleConversationsInLists()
        assertEquals(listOf("local-conv-first"), listed.map { it.id.value })
        assertEquals("Started by an agent", listed.single().summary)
        assertEquals(true, listed.single().hidden)
    }

    @Test
    fun freshAgentFirstAgentStartedConversationKeepsExistingSummary() {
        val fresh = conversation(
            id = "local-conv-named",
            hidden = true,
            agentId = "agent-media-steward",
            summary = "Audit library duplicates",
        )
        val listed = listOf(fresh).visibleConversationsInLists()
        assertEquals(listOf("local-conv-named"), listed.map { it.id.value })
        assertEquals("Audit library duplicates", listed.single().summary)
    }

    @Test
    fun agentWithVisibleConversationKeepsHiddenAgentStartedThreadsHidden() {
        val visible = conversation("conv-owner", hidden = false, agentId = "agent-meridian", summary = "Home")
        val agentStarted = conversation("conv-hidden-agent", hidden = true, agentId = "agent-meridian", summary = null)
        val listed = listOf(agentStarted, visible).visibleConversationsInLists()
        assertEquals(listOf("conv-owner"), listed.map { it.id.value })
    }

    @Test
    fun workerSubagentAndQuickAskThreadsStayHiddenEvenForFreshAgent() {
        val list = listOf(
            conversation("conv-work-lane", hidden = true, agentId = "agent-a", tags = listOf("lane:work")),
            conversation("conv-worker-tag", hidden = true, agentId = "agent-b", tags = listOf("role:worker")),
            conversation("conv-subagent-tag", hidden = true, agentId = "agent-c", tags = listOf("role:subagent")),
            conversation("conv-parent-tag", hidden = true, agentId = "agent-d", tags = listOf("parent:agent-root")),
            conversation("conv-quick-ask", hidden = true, agentId = "agent-e", tags = listOf("quick-ask")),
            conversation("conv-autonomous", hidden = true, agentId = "agent-f", conversationClass = ConversationClass.AUTONOMOUS),
            conversation("conv-archived", hidden = true, agentId = "agent-g", archived = true),
        )
        assertEquals(emptyList(), list.visibleConversationsInLists())
    }

    @Test
    fun untaggedSubagentWithUnsetHiddenIsExcluded() {
        val subagent = agent("sub", null, "type:reflection", "parent:agent-x")
        assertTrue(HiddenListFilter.isHidden(subagent))
        assertEquals(emptyList(), listOf(subagent).visibleInLists())
    }

    @Test
    fun explicitFalseWinsOverSubagentTags() {
        assertFalse(HiddenListFilter.isHidden(agent("shown", false, "type:general-purpose")))
    }

    @Test
    fun explicitTrueHidesAnAgent() {
        assertTrue(HiddenListFilter.isHidden(agent("hidden", true)))
    }

    @Test
    fun appServerSubagentRoleTagHidesAnAgent() {
        assertTrue(HiddenListFilter.isHidden(agent("sub", null, "origin:letta-code", "role:subagent")))
    }

    @Test
    fun otherRoleTagsStayVisible() {
        assertFalse(HiddenListFilter.isHidden(agent("tester", null, "role:tester", "project:x")))
    }

    @Test
    fun decodingHiddenTrueSetsTheConversationFlag() {
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString(
            Conversation.serializer(),
            """{"id":"conv-1","agent_id":"agent-1","hidden":true}""",
        )
        assertEquals(true, decoded.hidden)
        assertTrue(HiddenListFilter.isHidden(decoded))
    }
}
