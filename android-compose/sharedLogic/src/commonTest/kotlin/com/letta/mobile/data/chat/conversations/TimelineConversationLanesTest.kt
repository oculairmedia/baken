package com.letta.mobile.data.chat.conversations

import com.letta.mobile.data.chat.runtime.AgentConversationPage
import com.letta.mobile.data.chat.runtime.ChatGateway
import com.letta.mobile.data.model.Agent
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.shell.ShellHomePrompt
import com.letta.mobile.data.shell.ShellWorkspaceNavigator
import com.letta.mobile.data.shell.ShellWorkspaceState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineConversationLanesTest {
    private val agent = AgentId("agent")
    private val work = Conversation(ConversationId("work"), agent, lastMessageAt = "2026-03-01", tags = listOf("lane:work"))
    private val inbox = Conversation(ConversationId("inbox"), agent, lastMessageAt = "2026-02-01", tags = listOf("lane:inbox"))
    private val home = Conversation(ConversationId("home"), agent, lastMessageAt = "2026-01-01", tags = listOf("lane:home"))

    @Test
    fun initialOpeningPrefersOlderHome() = runTest {
        val base = IrohHost().chatGateway(backgroundScope)
        val gateway = object : ChatGateway by base {
            override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> = listOf(work, inbox, home)
        }
        val owner = TimelineConversations(backgroundScope, gateway, listOf(Agent(agent, name = "Agent")))
        runCurrent()
        owner.openInitial(routed = null, focused = agent, createIfNone = false)
        assertEquals(home.id, owner.selectedConversation)
    }

    @Test
    fun agentOpeningPrefersOlderHome() = runTest {
        val base = IrohHost().chatGateway(backgroundScope)
        val gateway = object : ChatGateway by base {
            override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> = listOf(work, inbox, home)
        }
        val owner = TimelineConversations(backgroundScope, gateway, listOf(Agent(agent, name = "Agent")))
        runCurrent()
        ShellWorkspaceNavigator(ShellWorkspaceState(), owner).openAgent(agent)
        assertEquals(home.id, owner.selectedConversation)
    }

    @Test
    fun homePromptTargetsOlderHome() = runTest {
        val base = IrohHost().chatGateway(backgroundScope)
        val gateway = object : ChatGateway by base {
            override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> = listOf(work, inbox, home)
        }
        val owner = TimelineConversations(backgroundScope, gateway, listOf(Agent(agent, name = "Agent")))
        runCurrent()
        ShellWorkspaceNavigator(ShellWorkspaceState(), owner).submitHomePrompt(ShellHomePrompt("hello", agent, null))
        assertEquals(home.id, owner.selectedConversation)
    }

    @Test
    fun postDeleteFallbackPrefersOlderHome() {
        val current = Conversation(ConversationId("selected"), agent)
        val state = TimelineConversationsState(conversations = listOf(current, work, inbox, home), selected = current.id)
        assertEquals(home.id, state.without(current.id).selected)
    }

    @Test
    fun existingChatSearchesPastFirstPageForHome() = runTest {
        val base = IrohHost().chatGateway(backgroundScope)
        val first = List(AgentConversationPage(agent).limit) { index ->
            Conversation(ConversationId("c-$index"), agent, tags = if (index == 0) emptyList() else listOf("lane:work"))
        }
        val gateway = object : ChatGateway by base {
            override suspend fun listAgentConversations(page: AgentConversationPage): List<Conversation> =
                if (page.after == null) first else listOf(home)
        }
        var selected: ConversationId? = null
        val result = gateway.existingChat(agent, MutableStateFlow(TimelineConversationsState())) { selected = it }
        assertEquals(home.id, result)
        assertEquals(home.id, selected)
    }
}
