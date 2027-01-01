package ca.oculair.baken.ui.shell

import ca.oculair.baken.data.lens.LensDestination
import ca.oculair.baken.data.desktopshell.ConversationTabsState
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellChatPort
import ca.oculair.baken.data.shell.ShellConversationRef
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import androidx.compose.runtime.saveable.SaverScope
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.ui.shell.workspace.lookup.ChatLookup
import ca.oculair.baken.ui.shell.workspace.lookup.resolveExactChat
import kotlinx.coroutines.test.runTest
import ca.oculair.baken.ui.shell.pages.home.readRecentStep
import ca.oculair.baken.ui.shell.workspace.openSearchHit
import ca.oculair.baken.ui.shell.header.UnifiedSearchHit
import ca.oculair.baken.ui.shell.header.UnifiedSearchKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/** letta-mobile-ckmub.17.3: the shared navigation drawer over the shared workspace (ported from the web's WebShellStateTest). */
class ShellWorkspaceBindingTest {
    private val now = Instant.parse("2026-10-11T12:00:00Z")
    private val roster = listOf("agent-1" to "Nora", "agent-2" to "Ada", "agent-3" to "Tom")

    @Test
    fun searchOutsideRecentsResolvesExactlyOnce() = runTest {
        val state = ShellWorkspaceState()
        val router = ShellWorkspaceNavigator(state, NoChat)
        router.openSearchHit(UnifiedSearchHit(UnifiedSearchKind.Messages, "old"))
        val requests = mutableListOf<ConversationId>()
        resolveExactChat(state, NoChat) { requests += it; Conversation(it, AgentId("agent-2")) }
        assertEquals(listOf(ConversationId("old")), requests)
        assertEquals(AgentId("agent-2"), state.focusedAgentId)
    }

    @Test
    fun backToOwnerlessLinkResolvesExactlyOnce() = runTest {
        val state = ShellWorkspaceState(ShellDestination.Chat(null, "old"))
        val router = ShellWorkspaceNavigator(state, NoChat)
        router.navigate(ShellDestination.Settings())
        assertTrue(router.back())
        val requests = mutableListOf<ConversationId>()
        resolveExactChat(state, NoChat) { requests += it; Conversation(it, AgentId("agent-2")) }
        assertEquals(listOf(ConversationId("old")), requests)
        assertEquals(AgentId("agent-2"), state.focusedAgentId)
    }

    @Test
    fun restoredTabResolvesAfterRestart() = runTest {
        val state = ShellWorkspaceState().apply { bindSource("host", 1) }
        ShellWorkspaceNavigator(state, NoChat).openConversation(ConversationId("old"))
        val restored = recreated(state).apply { bindSource("host", 2) }
        val requests = mutableListOf<ConversationId>()
        resolveExactChat(restored, NoChat) { requests += it; Conversation(it, AgentId("agent-2")) }
        assertEquals(listOf(ConversationId("old")), requests)
        assertEquals(AgentId("agent-2"), restored.focusedAgentId)
    }

    @Test
    fun alreadyListedPagesContinueInBoundedSteps() = runTest {
        var requests = 0
        val read = suspend { ++requests < 8 }
        assertTrue(readRecentStep(read))
        assertEquals(3, requests)
        assertTrue(readRecentStep(read))
        assertFalse(readRecentStep(read))
        assertEquals(8, requests)
    }

    @Test
    fun drawerOutsideFleetSurvivesBack() {
        val state = ShellWorkspaceState(ShellDestination.Chat("agent-1"))
        val router = ShellWorkspaceNavigator(state, NoChat)
        router.navDrawerActions {}.panel.onConversationSelected("old")
        assertEquals(AgentId("agent-1"), state.focusedAgentId)
        assertEquals(ConversationId("old"), state.selectedConversationId)
        router.navigate(ShellDestination.Settings())
        assertTrue(router.back())
        assertEquals(AgentId("agent-1"), state.focusedAgentId)
        assertEquals(ConversationId("old"), state.selectedConversationId)
    }

    @Test
    fun missingThenFailureThenRetry() = runTest {
        val state = ShellWorkspaceState()
        val id = ConversationId("old")
        ShellWorkspaceNavigator(state, NoChat).openConversation(id)
        assertEquals(ChatLookup.Missing, resolveExactChat(state, NoChat) { error("Conversation not found") })
        assertEquals(ChatLookup.Failed, resolveExactChat(state, NoChat) { error("failed") })
        assertEquals(ChatLookup.Opened, resolveExactChat(state, NoChat) { Conversation(it, AgentId("agent-1")) })
        assertEquals(AgentId("agent-1"), state.focusedAgentId)
    }

    @Test
    fun lateAnswerCannotReplaceNavigation() = runTest {
        val state = ShellWorkspaceState()
        val router = ShellWorkspaceNavigator(state, NoChat)
        router.openConversation(ConversationId("old"))
        resolveExactChat(state, NoChat) {
            router.openConversation(ConversationId("new"), AgentId("agent-2"))
            Conversation(it, AgentId("agent-1"))
        }
        assertEquals(ConversationId("new"), state.selectedConversationId)
    }

    @Test
    fun theFocusedAgentHeadsThePanelAndTheRestAreOnTheRail() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat())
        workspace.focusedAgentId = AgentId("agent-1")
        workspace.rosterChanged(roster.map { AgentId(it.first) })

        val drawer = workspace.navDrawerState(roster, now)

        assertEquals("Nora", drawer.panel.agent.name)
        assertEquals(listOf("Ada", "Tom"), drawer.rail.entries.map { it.name })
        assertTrue(drawer.panel.hiddenSections.isEmpty(), "every section shows")
        assertEquals(LensDestination.Conversations, drawer.panel.selectedSection)
    }

    @Test
    fun railAndPanelNavigateTheWorkspaceAndCloseTheDrawer() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat())
        workspace.rosterChanged(roster.map { AgentId(it.first) })
        var closed = 0
        val actions = ShellWorkspaceNavigator(workspace, NoChat).navDrawerActions(afterNavigate = { closed += 1 })

        actions.panel.onOpenSettings()
        assertEquals(ShellDestination.Settings(), workspace.destination)
        assertTrue(workspace.navDrawerState(roster, now).panel.settingsSelected)

        actions.rail.onHome()
        assertTrue(workspace.navDrawerState(roster, now).rail.homeSelected)

        actions.rail.onAgentSelected("agent-2")
        assertEquals(ShellDestination.Chat("agent-2"), workspace.destination)

        actions.panel.onOpenSection(LensDestination.Memory)
        assertEquals(ShellDestination.Memory("agent-2"), workspace.destination)
        assertEquals(4, closed)
    }

    private fun recreated(state: ShellWorkspaceState): ShellWorkspaceState {
        val saved = with(ShellWorkspaceSaver) { SaverScope { true }.save(state) }
        return requireNotNull(ShellWorkspaceSaver.restore(requireNotNull(saved)))
    }

    @Test
    fun aRecreationKeepsTheAgentAndConversationTheUserIsIn() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat())
        workspace.rosterChanged(roster.map { AgentId(it.first) })
        workspace.navigate(ShellDestination.Chat("agent-3"))
        val request = workspace.requestToken()
        assertTrue(workspace.conversationShown(request, ConversationId("conv-9"), AgentId("agent-3")))

        val restored = recreated(workspace)
        restored.rosterChanged(roster.map { AgentId(it.first) })

        assertEquals(AgentId("agent-3"), restored.focusedAgentId, "rotation must not fall back to the roster's first agent")
        assertEquals(ConversationId("conv-9"), restored.selectedConversationId)
        assertEquals(ShellDestination.Chat("agent-3", "conv-9"), restored.destination)
    }

    @Test
    fun recreationKeepsTheWholeSourceBoundWorkspaceUnderAnEditor() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat()).apply {
            bindSource("source-a", 7)
            navigate(ShellDestination.Chat("agent-3", "conv-9"))
            tabs = ConversationTabsState(listOf("conv-1", "conv-2"), "conv-9")
            railExpanded = true
            navigate(ShellDestination.AgentEditor("agent-2"))
        }

        val restored = recreated(workspace)
        restored.bindSource("source-a", 7)

        assertEquals("source-a", restored.sourceKey)
        assertEquals(workspace.snapshot(), restored.snapshot())
        assertEquals(ShellDestination.Chat("agent-3", "conv-9"), restored.pageFor(null, null))
        assertEquals(ShellDestination.AgentEditor("agent-2"), restored.agentEditor)
    }

    @Test
    fun recreationKeepsTheNewAgentEditorAboveTheSameChat() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat("agent-3", "conv-9")).apply {
            bindSource("source-a", 7)
            openNewAgent()
        }
        val restored = recreated(workspace)
        restored.bindSource("source-a", 7)
        assertEquals("source-a", restored.sourceKey)
        assertEquals(workspace.snapshot(), restored.snapshot())
        assertEquals(ShellDestination.AgentEditor(), restored.agentEditor)
        assertEquals(ShellDestination.Chat("agent-3", "conv-9"), restored.pageFor(null, null))
    }

    @Test
    fun aRecreationKeepsTheRailWidthAndAnOtherPage() {
        val workspace = ShellWorkspaceState(ShellDestination.Home)
        workspace.railExpanded = true
        workspace.navigate(ShellDestination.Memory("agent-2"))

        val restored = recreated(workspace)

        assertTrue(restored.railExpanded)
        assertEquals(ShellDestination.Memory("agent-2"), restored.destination)
    }

    @Test
    fun aRecreationOfAFreshWorkspaceStaysOnHome() {
        val restored = recreated(ShellWorkspaceState(ShellDestination.Home))
        assertEquals(ShellDestination.Home, restored.destination)
        assertFalse(restored.railExpanded)
    }

    @Test
    fun noRosterLeavesThePanelNameless() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat())
        workspace.rosterChanged(emptyList())
        val drawer = workspace.navDrawerState(emptyList(), now)
        assertEquals("", drawer.panel.agent.name)
        assertFalse(drawer.panel.home)
    }

    @Test
    fun missingRosterKeepsTheRequestedAgentInThePanel() {
        val workspace = ShellWorkspaceState(ShellDestination.Chat("agent-3"))
        val drawer = workspace.navDrawerState(emptyList(), now)

        assertEquals("agent-3", drawer.panel.agent.agentId)
        assertEquals("", drawer.panel.agent.name)
    }

    private object NoChat : ShellChatPort {
        override fun conversations(): List<ShellConversationRef> = emptyList()
        override val selectedConversation: ConversationId? = null
        override fun selectConversation(conversation: ConversationId) = Unit
        override fun createConversationForAgent(agent: AgentId, onCreated: (ConversationId) -> Unit) = Unit
        override fun startNewChat(agent: AgentId?) = Unit
        override fun send(conversation: ConversationId, text: String) = Unit
        override fun stageComposerText(text: String) = Unit
    }
}
