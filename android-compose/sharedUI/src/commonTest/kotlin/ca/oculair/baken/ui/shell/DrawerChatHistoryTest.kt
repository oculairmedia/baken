package ca.oculair.baken.ui.shell

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.CurrentFocus
import ca.oculair.baken.data.shell.CurrentFocusChatMode
import ca.oculair.baken.data.shell.SessionShellChatPort
import ca.oculair.baken.data.shell.ShellChatPort
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.shell.backOrHome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DrawerChatHistoryTest {
    private val state = ShellWorkspaceState().apply { bindSource("host", 1) }
    private val port = object : ShellChatPort by SessionShellChatPort() {
        override fun selectConversation(conversation: ConversationId) {
            val exact = CurrentFocus("chat", state.focusedAgentId, conversation, CurrentFocusChatMode.Exact)
            if (state.currentFocus != exact) state.selectFocus(exact)
        }
    }
    private val navigator = ShellWorkspaceNavigator(state, port)

    private fun pick(agent: String, chat: String) {
        navigator.navDrawerActions {}.rail.onAgentSelected(agent)
        val pending = state.requestToken()
        if (pending.mode == CurrentFocusChatMode.Resume) {
            check(state.conversationShown(pending, ConversationId(chat), AgentId(agent)))
        }
        check(state.selectedConversationId == ConversationId(chat))
    }

    @Test
    fun lateRailResumeIsOnePlace() {
        pick("a", "126")
        pick("b", "178")
        navigator.backOrHome()
        assertEquals(ShellDestination.Chat("a", "126"), state.destination)
        assertTrue(navigator.forward())
        assertEquals(ShellDestination.Chat("b", "178"), state.destination)
    }

    @Test
    fun threeChatsAndSettingsRetraceVisiblePlaces() {
        pick("a", "120")
        navigator.navDrawerActions {}.panel.onConversationSelected("123")
        navigator.navigate(ShellDestination.Settings())
        navigator.navDrawerActions {}.panel.onConversationSelected("126")
        assertEquals(ConversationId("126"), state.selectedConversationId)
        navigator.backOrHome()
        assertEquals(ShellDestination.Settings(), state.destination)
        navigator.backOrHome()
        assertEquals(ConversationId("123"), state.selectedConversationId)
        navigator.backOrHome()
        assertEquals(ConversationId("120"), state.selectedConversationId)
        navigator.backOrHome()
        assertEquals(ShellDestination.Home, state.destination)
    }

    @Test
    fun returningToTheFirstChatByChoicePreservesBothSteps() {
        pick("a", "126")
        pick("b", "178")
        pick("a", "126")
        assertTrue(navigator.back())
        assertEquals(ShellDestination.Chat("b", "178"), state.destination)
        assertTrue(navigator.back())
        assertEquals(ShellDestination.Chat("a", "126"), state.destination)
    }

    @Test
    fun resolvingTheSameChatAgainDoesNotLeaveAnInvisibleStep() {
        pick("a", "126")
        pick("b", "178")
        pick("b", "178")
        navigator.backOrHome()
        assertEquals(ShellDestination.Chat("a", "126"), state.destination)
    }
}
