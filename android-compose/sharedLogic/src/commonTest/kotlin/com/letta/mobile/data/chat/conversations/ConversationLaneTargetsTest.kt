package com.letta.mobile.data.chat.conversations

import com.letta.mobile.data.chat.runtime.ChatSessionReducer
import com.letta.mobile.data.chat.runtime.ChatSessionState
import com.letta.mobile.data.chat.runtime.defaultHumanChat
import com.letta.mobile.data.chat.runtime.toChatConversationSummaries
import com.letta.mobile.data.home.preferredComposerConversationId
import com.letta.mobile.data.home.toFleetConversation
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.primaryHumanConversation
import com.letta.mobile.data.shell.ShellChatPort
import com.letta.mobile.data.shell.ShellConversationRef
import com.letta.mobile.data.shell.ShellHomePrompt
import com.letta.mobile.data.shell.ShellWorkspaceNavigator
import com.letta.mobile.data.shell.ShellWorkspaceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConversationLaneTargetsTest {
    private val agent = AgentId("owner")
    private val home = Conversation(ConversationId("home"), agent, tags = listOf("lane:home"), lastMessageAt = "2020-01-01T00:00:00Z")
    private val inbox = Conversation(ConversationId("inbox"), agent, tags = listOf("lane:inbox"), lastMessageAt = "2026-01-01T00:00:00Z")
    private val work = Conversation(
        ConversationId("work"), agent, tags = listOf("lane:work", "bead:task"), lastMessageAt = "2026-11-02T00:00:00Z",
    )
    private val records = listOf(work, inbox, home)

    @Test
    fun everyImplicitHumanTargetResumesHomeInsteadOfNewerInboxOrWork() {
        val summaries = records.toChatConversationSummaries()
        assertEquals(home.id, records.primaryHumanConversation()?.id)
        assertEquals(home.id.value, summaries.defaultHumanChat()?.id)
        assertEquals(home.id.value, ChatSessionReducer.conversationsLoaded(ChatSessionState(), summaries).selectedConversationId)
        assertEquals(home.id.value, preferredComposerConversationId(records.mapNotNull { it.toFleetConversation() }, agent.value))
        assertEquals(home.id, ShellWorkspaceState().resolveAgentChat(agent, refs()))
        val port = Port(refs())
        ShellWorkspaceNavigator(ShellWorkspaceState(), port).submitHomePrompt(ShellHomePrompt("Hello", agent, agent))
        assertEquals(home.id, port.sentTo)
    }

    @Test
    fun workAndInboxAloneCannotBecomeImplicitHumanSendTargets() {
        val onlyRecords = listOf(work, inbox)
        assertNull(onlyRecords.primaryHumanConversation())
        assertNull(onlyRecords.toChatConversationSummaries().defaultHumanChat())
        assertNull(preferredComposerConversationId(onlyRecords.mapNotNull { it.toFleetConversation() }, agent.value))
        assertNull(ShellWorkspaceState().resolveAgentChat(agent, refs().take(2)))
        val port = Port(refs())
        port.selected = work.id
        ShellWorkspaceNavigator(ShellWorkspaceState(), port).sendToSelectedConversation("Hello")
        assertNull(port.sentTo)
        assertEquals("Hello", port.staged)
    }

    @Test
    fun legacyCachedRecordsAreNotTargetsUntilLaneMetadataArrives() {
        val cached = work.copy(tags = emptyList(), laneMetadataKnown = false)
        assertNull(listOf(cached).primaryHumanConversation())
        assertNull(listOf(cached).toChatConversationSummaries().defaultHumanChat())
        assertNull(preferredComposerConversationId(listOf(cached).mapNotNull { it.toFleetConversation() }, agent.value))
    }

    private fun refs() = records.map { ShellConversationRef(it.id, it.agentId, it.lastMessageAt.orEmpty(), it.tags) }

    private class Port(private val records: List<ShellConversationRef>) : ShellChatPort {
        var sentTo: ConversationId? = null
        var selected: ConversationId? = null
        var staged: String? = null
        override fun conversations() = records
        override val selectedConversation: ConversationId? get() = selected
        override fun selectConversation(conversation: ConversationId) { selected = conversation }
        override fun createConversationForAgent(agent: AgentId, onCreated: (ConversationId) -> Unit) { onCreated(ConversationId("new")) }
        override fun startNewChat(agent: AgentId?) { selected = null }
        override fun send(conversation: ConversationId, text: String) { sentTo = conversation }
        override fun stageComposerText(text: String) { staged = text }
    }
}
