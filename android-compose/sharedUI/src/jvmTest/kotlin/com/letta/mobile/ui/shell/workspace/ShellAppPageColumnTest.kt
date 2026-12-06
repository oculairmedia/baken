@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.desktopshell.ShellLayoutEvent
import com.letta.mobile.data.desktopshell.ShellLayoutReducer
import com.letta.mobile.data.desktopshell.ShellLayoutState
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.layout.ShellLayoutConfig
import com.letta.mobile.ui.shell.rail.ShellLibraryRailState
import com.letta.mobile.ui.shell.rail.ShellRailFocus
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelState
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelTags
import com.letta.mobile.ui.shell.sidebar.ShellAppPageColumnTags
import com.letta.mobile.ui.shell.sidebar.ShellPanelAgent
import com.letta.mobile.ui.theme.LettaDimens
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PageTag = "app-page-test-page"
private const val Title = "Window title"
private val Toggle = ShellWorkspaceHeaderTags.SIDEBAR_TOGGLE

/**
 * The wide window's panel column on app-wide pages (a "Back to <agent>" column in place of the agent
 * panel), and the header's sidebar control only where the panel can show, at 360, 700, 760 and
 * 1200 dp. The layout state runs through the shared reducer as a host binds it: the measured width
 * feeds it and its visibility feeds the workspace.
 */
class ShellAppPageColumnTest {
    private class Harness {
        var page: ShellDestination by mutableStateOf(ShellDestination.Settings())
        var width: Dp by mutableStateOf(1200.dp)
        var layout: ShellLayoutState by mutableStateOf(ShellLayoutState())
        val navigated = mutableListOf<ShellDestination>()

        fun state() = LettaShellWorkspaceState(
            header = ShellWorkspaceHeaderState(
                title = Title,
                sidebar = ShellSidebarControl(collapsed = !layout.isSidebarVisible, onToggle = ::toggle),
            ),
            navigation = ShellWorkspaceNavigation(
                rail = ShellLibraryRailState(
                    agents = listOf("agent-a" to "Ada", "agent-b" to "Bo"),
                    focus = ShellRailFocus(selectedAgentId = "agent-a"),
                ),
                panel = ShellAgentPanelState(agent = ShellPanelAgent(name = "Ada", agentId = "agent-a")),
                page = page,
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

        val host = LettaShellWorkspaceHost(
            actions = ShellWorkspaceNavigationActions(onNavigate = { navigated += it }),
            slots = LettaShellWorkspaceSlots(
                main = { modifier -> Text("The page", modifier.testTag(PageTag)) },
                agentCard = {},
                sidePane = {},
                overlays = {},
            ),
            chrome = ShellWindowChrome.Inline,
            drawer = ShellWorkspaceDrawer(),
            events = ShellWorkspaceEvents(onWidthChanged = ::widthChanged),
        )
    }

    private fun ComposeUiTest.mount(harness: Harness) {
        setContent { LettaShellWorkspace(harness.state(), harness.host, Modifier.size(harness.width, 800.dp)) }
        waitForIdle()
    }

    @Test
    fun at1200TheBackColumnTakesThePanelsPlaceBetweenTheRailAndThePage() = runComposeUiTest {
        mount(Harness())

        onNodeWithTag(ShellAgentPanelTags.PANEL).assertDoesNotExist()
        onNodeWithTag(ShellAgentPanelTags.NEW_CHAT).assertDoesNotExist()
        onNodeWithTag(ShellAgentPanelTags.AGENT_MENU).assertDoesNotExist()
        onNode(hasTestTag(ShellAppPageColumnTags.BACK) and hasText("Back to Ada")).assertExists()
        onNodeWithTag(ShellAppPageColumnTags.COLUMN).assertWidthIsEqualTo(LettaDimens.Pane.agentPanelWidth)
        val column = onNodeWithTag(ShellAppPageColumnTags.COLUMN).getUnclippedBoundsInRoot()
        val back = onNodeWithTag(ShellAppPageColumnTags.BACK).getUnclippedBoundsInRoot()
        val page = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
        assertTrue(column.left >= LettaDimens.Pane.railWidth, "column $column is not right of the rail")
        assertTrue(back.left >= column.left && back.right <= column.right, "back row $back is not inside the column $column")
        assertTrue(back.top - column.top <= LettaDimens.Space.xxl, "back row $back is not at the head of the column $column")
        assertTrue(page.left >= column.right, "page $page overlaps the column $column")
        // The panel can show here, so its toggle stays.
        onNodeWithTag(Toggle).assertExists()
    }

    @Test
    fun at1200AnAgentPageKeepsTheAgentPanel() = runComposeUiTest {
        mount(Harness().apply { page = ShellDestination.Memory("agent-a") })

        onNodeWithTag(ShellAgentPanelTags.PANEL).assertExists().assertWidthIsEqualTo(LettaDimens.Pane.agentPanelWidth)
        onNodeWithTag(ShellAppPageColumnTags.COLUMN).assertDoesNotExist()
    }

    @Test
    fun backReturnsToTheAgentsLastPage() = runComposeUiTest {
        val harness = Harness().apply { page = ShellDestination.Memory("agent-a") }
        mount(harness)
        harness.page = ShellDestination.Providers
        waitForIdle()

        onNodeWithTag(ShellAppPageColumnTags.BACK).performClick()
        runOnIdle { assertEquals(listOf<ShellDestination>(ShellDestination.Memory("agent-a")), harness.navigated) }
    }

    @Test
    fun backWithNoAgentPageSeenReturnsToTheAgentsChat() = runComposeUiTest {
        val harness = Harness()
        mount(harness)

        onNodeWithTag(ShellAppPageColumnTags.BACK).performClick()
        runOnIdle { assertEquals(listOf<ShellDestination>(ShellDestination.Chat()), harness.navigated) }
    }

    @Test
    fun at760TheHeaderDropsTheSidebarToggleAndStartsWithTheTitle() = runComposeUiTest {
        val harness = Harness().apply { page = ShellDestination.Chat() }
        mount(harness)
        val titleWithToggle = onNodeWithText(Title).getUnclippedBoundsInRoot()
        val toggle = onNodeWithTag(Toggle).getUnclippedBoundsInRoot()
        assertTrue(titleWithToggle.left >= toggle.right, "title $titleWithToggle is not after the toggle $toggle at 1200 dp")

        harness.width = 760.dp
        waitForIdle()

        onNodeWithTag(LettaShellWorkspaceTags.WIDE).assertExists()
        onNodeWithTag(Toggle).assertDoesNotExist()
        onNodeWithTag(ShellAgentPanelTags.PANEL).assertDoesNotExist()
        onNodeWithTag(ShellAppPageColumnTags.COLUMN).assertDoesNotExist()
        val title = onNodeWithText(Title).getUnclippedBoundsInRoot()
        assertTrue(title.left < titleWithToggle.left, "title $title did not move into the toggle's place at 760 dp")
        val page = onNodeWithTag(PageTag).getUnclippedBoundsInRoot()
        val panelEdge = LettaDimens.Pane.railWidth + LettaDimens.Pane.agentPanelWidth
        assertTrue(page.left < panelEdge, "page $page still leaves room for a panel column at 760 dp")
    }

    @Test
    fun at760CtrlBDoesNothingSoThePanelIsStillThereWhenTheWindowWidens() = runComposeUiTest {
        val harness = Harness().apply {
            page = ShellDestination.Chat()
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
        onNodeWithTag(ShellAppPageColumnTags.COLUMN).assertDoesNotExist()
        onNodeWithTag(ShellWorkspaceHeaderTags.MENU_BUTTON).assertExists()
    }
}
