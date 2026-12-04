package com.letta.mobile.data.shell

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The workspace's back and forward history, through the navigator verbs every surface uses. */
class ShellNavigationHistoryTest {
    private val a = AgentId("a")
    private val b = AgentId("b")
    private val a1 = ConversationId("a1")
    private val b2 = ConversationId("b2")

    @Test
    fun backAndForwardRetraceConversationsAndReloadTheChat() {
        val (state, chat, navigator) = setUp()
        navigator.openConversation(a1)
        navigator.openConversation(b2)

        assertTrue(navigator.back())
        assertEquals(CurrentFocus("chat", a, a1, CurrentFocusChatMode.Exact), state.currentFocus)
        assertEquals(a1, chat.selected.last())

        assertTrue(navigator.forward())
        assertEquals(CurrentFocus("chat", b, b2, CurrentFocusChatMode.Exact), state.currentFocus)
        assertEquals(b2, chat.selected.last())
        assertFalse(navigator.forward())
    }

    @Test
    fun backFromTheFirstPlaceReturnsHomeAndThenHasNothingBehind() {
        val (state, _, navigator) = setUp()
        navigator.openConversation(a1)

        assertTrue(navigator.back())
        assertEquals(ShellDestination.Home, state.page)
        assertFalse(navigator.back())
    }

    @Test
    fun navigatingAfterAStepBackForgetsWhatWasAhead() {
        val (state, _, navigator) = setUp()
        navigator.openConversation(a1)
        navigator.openConversation(b2)
        navigator.back()
        navigator.navigate(ShellDestination.Home)

        assertFalse(state.navigationHistory.canGoForward)
        assertTrue(navigator.back())
        assertEquals(a1, state.currentFocus.conversationId)
    }

    @Test
    fun aResolvedResumeIsRememberedAsTheConversationItLanded() {
        val (state, _, navigator) = setUp()
        navigator.openAgent(a)
        navigator.openConversation(b2)

        navigator.back()
        assertEquals(CurrentFocus("chat", a, a1, CurrentFocusChatMode.Exact), state.currentFocus)
    }

    @Test
    fun theAgentEditorIsAStepOfItsOwn() {
        val (state, _, navigator) = setUp()
        navigator.openConversation(a1)
        state.agentEditor = ShellDestination.AgentEditor(a.value)

        assertTrue(navigator.back())
        assertEquals(null, state.agentEditor)
        assertEquals(a1, state.currentFocus.conversationId)
        assertTrue(navigator.forward())
        assertEquals(ShellDestination.AgentEditor(a.value), state.agentEditor)
    }

    @Test
    fun aNewSourceStartsWithNoHistory() {
        val (state, _, navigator) = setUp()
        navigator.openConversation(a1)
        state.bindSource("elsewhere", 2)

        assertFalse(state.navigationHistory.canGoBack)
        assertFalse(navigator.back())
    }

    private fun setUp(): Triple<ShellWorkspaceState, RecordingChat, ShellWorkspaceNavigator> {
        val state = ShellWorkspaceState().apply { bindSource("source", 1) }
        val chat = RecordingChat(listOf(ShellConversationRef(a1, a, "2026-12-04"), ShellConversationRef(b2, b, "2026-12-04")))
        return Triple(state, chat, ShellWorkspaceNavigator(state, chat))
    }

    private class RecordingChat(private val all: List<ShellConversationRef>) : ShellChatPort {
        val selected = mutableListOf<ConversationId>()
        override val selectedConversation: ConversationId? get() = selected.lastOrNull()
        override fun conversations(): List<ShellConversationRef> = all
        override fun selectConversation(conversation: ConversationId) {
            selected += conversation
        }
        override fun createConversationForAgent(agent: AgentId, onCreated: (ConversationId) -> Unit) = Unit
        override fun startNewChat(agent: AgentId?) = Unit
        override fun send(conversation: ConversationId, text: String) = Unit
        override fun stageComposerText(text: String) = Unit
    }
}
