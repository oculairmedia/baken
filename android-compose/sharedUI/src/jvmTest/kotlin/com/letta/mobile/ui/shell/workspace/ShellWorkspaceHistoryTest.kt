@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.desktopshell.ShellLayoutEvent
import com.letta.mobile.data.desktopshell.ShellLayoutReducer
import com.letta.mobile.data.desktopshell.ShellLayoutState
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.shell.SessionShellChatPort
import com.letta.mobile.data.shell.ShellChatPort
import com.letta.mobile.data.shell.ShellConversationRef
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellWorkspaceNavigator
import com.letta.mobile.data.shell.ShellWorkspaceState
import com.letta.mobile.data.shell.layout.ShellLayoutConfig
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelTags
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.lettaColorScheme
import com.letta.mobile.ui.theme.lettaPageGutter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

private const val PageTag = "app-page-test-page"
private const val Title = "Window title"
private val Toggle = ShellWorkspaceHeaderTags.SIDEBAR_TOGGLE

private val Back = ShellWorkspaceHeaderTags.HISTORY_BACK
private val Forward = ShellWorkspaceHeaderTags.HISTORY_FORWARD
private val Ada = AgentId("agent-a")
private val Original = ConversationId("ada-original")
private val Newer = ConversationId("ada-newer")

/** Exercises Providers geometry and shared history controls at the workspace's real breakpoints. */
class ShellWorkspaceHistoryTest {
    private class RecordingChat : ShellChatPort by SessionShellChatPort() {
        val selections = mutableListOf<ConversationId>()
        override val selectedConversation: ConversationId? get() = selections.lastOrNull()

        override fun conversations() = listOf(
            ShellConversationRef(Original, Ada, "2026-12-03"),
            ShellConversationRef(Newer, Ada, "2026-12-04"),
        )

        override fun selectConversation(conversation: ConversationId) {
            selections += conversation
        }
    }

    private class Harness {
        var width: Dp by mutableStateOf(1200.dp)
        var layout: ShellLayoutState by mutableStateOf(ShellLayoutState())
        val workspace = ShellWorkspaceState().apply { bindSource("source", 1) }
        val chat = RecordingChat()
        val navigator = ShellWorkspaceNavigator(workspace, chat)

        fun state() = LettaShellWorkspaceState(
            header = ShellWorkspaceHeaderState(
                title = Title,
                sidebar = ShellSidebarControl(collapsed = !layout.isSidebarVisible, onToggle = ::toggle),
            ),
            navigation = workspace.workspaceNavigation(
                agents = listOf(Ada.value to "Ada"),
                now = Instant.parse("2026-12-05T00:00:00Z"),
            ),
            layout = ShellWorkspaceLayout(lanes = ShellLayoutConfig.Default, sidebarVisible = layout.isSidebarVisible),
        )

        fun widthChanged(widthDp: Float) {
            layout = ShellLayoutReducer.reduce(layout, ShellLayoutEvent.WindowWidthChanged(widthDp))
        }

        /** What Ctrl+B and the header toggle both dispatch. */
        fun toggle() {
            layout = ShellLayoutReducer.reduce(layout, ShellLayoutEvent.ToggleSidebar)
        }

        fun host(chrome: ShellWindowChrome = ShellWindowChrome.Inline) = LettaShellWorkspaceHost(
            actions = navigator.workspaceNavigationActions(),
            slots = LettaShellWorkspaceSlots(
                main = { modifier -> Text("The page", modifier.fillMaxWidth().testTag(PageTag)) },
                agentCard = {},
                sidePane = {},
                overlays = {},
            ),
            chrome = chrome,
            drawer = ShellWorkspaceDrawer(),
            events = ShellWorkspaceEvents(onWidthChanged = ::widthChanged),
        )
    }

    private fun ComposeUiTest.mount(harness: Harness) {
        val host = harness.host()
        setContent { LettaShellWorkspace(harness.state(), host, Modifier.size(harness.width, 800.dp)) }
        waitForIdle()
    }

    @Test
    fun availableHistoryArrowsUseWhiteOnDarkAndSurfaceInkOnLight() {
        val dark = lettaColorScheme(dark = true)
        val light = lettaColorScheme(dark = false)
        assertEquals(Color.White, dark.historyArrowTint(enabled = true))
        assertEquals(Color.White.copy(alpha = LettaDimens.Alpha.disabled), dark.historyArrowTint(enabled = false))
        assertEquals(light.onSurface, light.historyArrowTint(enabled = true))
        assertEquals(light.onSurface.copy(alpha = LettaDimens.Alpha.disabled), light.historyArrowTint(enabled = false))
    }

    @Test
    fun at1200ProvidersUsesTheWidthOfTheFormerBackColumn() = runComposeUiTest {
        val harness = Harness().apply { navigator.openConversation(Original) }
        mount(harness)
        onNodeWithTag(ShellAgentPanelTags.PANEL).assertWidthIsEqualTo(LettaDimens.Pane.agentPanelWidth)
        val chatPage = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
        val backBounds = onNodeWithTag(Back).getUnclippedBoundsInRoot()
        val forwardBounds = onNodeWithTag(Forward).getUnclippedBoundsInRoot()

        runOnIdle { harness.navigator.navigate(ShellDestination.Providers) }

        onNodeWithTag(ShellAgentPanelTags.PANEL).assertDoesNotExist()
        onNodeWithTag(ShellAgentPanelTags.NEW_CHAT).assertDoesNotExist()
        onNodeWithTag(ShellAgentPanelTags.AGENT_MENU).assertDoesNotExist()
        onNodeWithTag(Toggle).assertDoesNotExist()
        val providersPage = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
        assertTrue(
            chatPage.left - providersPage.left >= LettaDimens.Pane.agentPanelWidth,
            "Providers starts at ${providersPage.left}, Chat at ${chatPage.left}",
        )
        assertEquals(chatPage.right, providersPage.right)
        assertEquals(backBounds, onNodeWithTag(Back).getUnclippedBoundsInRoot())
        assertEquals(forwardBounds, onNodeWithTag(Forward).getUnclippedBoundsInRoot())

        onNodeWithTag(Back).performClick()
        onNodeWithTag(ShellAgentPanelTags.PANEL).assertWidthIsEqualTo(LettaDimens.Pane.agentPanelWidth)
        assertEquals(chatPage, onNodeWithTag(PageTag).getUnclippedBoundsInRoot())
    }

    @Test
    fun wideHistoryControlsReloadTheExactConversationAndDiscardTheForwardBranch() = runComposeUiTest {
        val harness = Harness()
        mount(harness)
        onNodeWithTag(Back).assertContentDescriptionEquals("Back").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag(Forward).assertContentDescriptionEquals("Forward").assertIsDisplayed().assertIsNotEnabled()

        runOnIdle {
            harness.navigator.openConversation(Original)
            harness.navigator.navigate(ShellDestination.Providers)
        }
        onNodeWithTag(Back).assertIsEnabled().performClick()
        runOnIdle {
            assertTrue(harness.workspace.page is ShellDestination.Chat)
            assertEquals(Original, harness.workspace.currentFocus.conversationId)
            assertEquals(listOf(Original, Original), harness.chat.selections)
        }
        onNodeWithTag(Forward).assertIsEnabled().performClick()
        runOnIdle { assertEquals(ShellDestination.Providers, harness.workspace.page) }
        onNodeWithTag(Forward).assertIsNotEnabled()

        onNodeWithTag(Back).performClick()
        runOnIdle { harness.navigator.openConversation(Newer) }

        onNodeWithTag(Forward).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag(Back).performClick()
        runOnIdle { assertEquals(Original, harness.workspace.currentFocus.conversationId) }
    }

    @Test
    fun historyControlsStayVisibleWithTheWideSidebarCollapsed() = runComposeUiTest {
        val harness = Harness().apply { navigator.openConversation(Original) }
        mount(harness)
        onNodeWithTag(Toggle).performClick()
        onNodeWithTag(ShellAgentPanelTags.PANEL).assertDoesNotExist()
        onNodeWithTag(Back).assertIsDisplayed().assertIsEnabled()
        onNodeWithTag(Forward).assertIsDisplayed().assertIsNotEnabled()

        runOnIdle { harness.navigator.navigate(ShellDestination.Providers) }
        onNodeWithTag(Back).performClick()
        onNodeWithTag(ShellAgentPanelTags.PANEL).assertDoesNotExist()
        onNodeWithTag(Forward).assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun compactHoistedHistoryControlsUseTheSameNavigator() = runComposeUiTest {
        val harness = Harness()
        var header by mutableStateOf<ShellWorkspaceHeaderState?>(null)
        val host = harness.host(ShellWindowChrome.Hoisted { header = it })
        setContent {
            Column {
                header?.let { ShellWorkspaceHeader(it) }
                LettaShellWorkspace(harness.state(), host, Modifier.size(500.dp, 750.dp))
            }
        }
        val title = onNodeWithText(Title).getUnclippedBoundsInRoot()
        assertEquals(lettaPageGutter(false), title.left)
        assertTrue(onNodeWithTag(Back).getUnclippedBoundsInRoot().left >= title.right)
        onNodeWithTag(Back).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag(Forward).assertIsDisplayed().assertIsNotEnabled()

        runOnIdle {
            harness.navigator.openConversation(Original)
            harness.navigator.navigate(ShellDestination.Providers)
        }

        onNodeWithTag(Back).assertIsDisplayed().performClick()
        runOnIdle { assertEquals(Original, harness.workspace.currentFocus.conversationId) }
        onNodeWithTag(Forward).assertIsDisplayed().performClick()
        runOnIdle { assertEquals(ShellDestination.Providers, harness.workspace.page) }
    }

    @Test
    fun at760TheHeaderDropsTheSidebarToggleAndStartsWithTheTitle() = runComposeUiTest {
        val harness = Harness().apply { navigator.openConversation(Original) }
        mount(harness)
        val titleWithToggle = onNodeWithText(Title).getUnclippedBoundsInRoot()
        val toggle = onNodeWithTag(Toggle).getUnclippedBoundsInRoot()
        assertTrue(titleWithToggle.left >= toggle.right, "title $titleWithToggle is not after the toggle $toggle at 1200 dp")

        harness.width = 760.dp
        waitForIdle()

        onNodeWithTag(LettaShellWorkspaceTags.WIDE).assertExists()
        onNodeWithTag(Toggle).assertDoesNotExist()
        onNodeWithTag(ShellAgentPanelTags.PANEL).assertDoesNotExist()
        val title = onNodeWithText(Title).getUnclippedBoundsInRoot()
        assertTrue(title.left < titleWithToggle.left, "title $title did not move into the toggle's place at 760 dp")
        val page = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
        val panelEdge = LettaDimens.Pane.railWidth + LettaDimens.Pane.agentPanelWidth
        assertTrue(page.left < panelEdge, "page $page still leaves room for a panel column at 760 dp")
    }

    @Test
    fun at760CtrlBDoesNothingSoThePanelIsStillThereWhenTheWindowWidens() = runComposeUiTest {
        val harness = Harness().apply {
            navigator.openConversation(Original)
            width = 760.dp
        }
        mount(harness)

        runOnIdle { harness.toggle() }
        waitForIdle()
        runOnIdle { assertTrue(!harness.layout.hasExplicitPreference, "Ctrl+B below the breakpoint recorded a choice") }

        harness.width = 1200.dp
        waitForIdle()
        onNodeWithTag(ShellAgentPanelTags.PANEL).assertExists()
        onNodeWithTag(Toggle).assertExists()
    }

    @Test
    fun at700AndAt360TheCompactWindowHasNoToggleAndNoPanelColumn() = runComposeUiTest {
        val harness = Harness().apply { width = 700.dp }
        mount(harness)
        assertCompactWithoutColumns()

        harness.width = 360.dp
        waitForIdle()
        assertCompactWithoutColumns()
        val page = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
        assertEquals(0.dp, page.left, "the compact page does not start at the window's edge")
    }

    private fun ComposeUiTest.assertCompactWithoutColumns() {
        onNodeWithTag(LettaShellWorkspaceTags.COMPACT).assertExists()
        onNodeWithTag(Toggle).assertDoesNotExist()
        val page = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
        val drawerPanel = onNodeWithTag(ShellAgentPanelTags.PANEL).getUnclippedBoundsInRoot()
        assertTrue(drawerPanel.right <= page.left, "the closed drawer overlaps the page at $drawerPanel")
        onNodeWithTag(ShellWorkspaceHeaderTags.MENU_BUTTON).assertExists()
        onNodeWithTag(Back).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag(Forward).assertIsDisplayed().assertIsNotEnabled()
    }
}
