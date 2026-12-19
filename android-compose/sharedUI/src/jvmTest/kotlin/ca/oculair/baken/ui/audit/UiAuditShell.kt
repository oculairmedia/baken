package ca.oculair.baken.ui.audit

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.lens.LensDestination
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaPaneDefaults
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellCanvasRowModel
import ca.oculair.baken.ui.shell.sidebar.ShellConversationRowModel
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceSlots
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.ShellSidebarControl
import ca.oculair.baken.ui.shell.workspace.ShellWindowChrome
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceDrawer
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceEvents
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceLayout
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigation
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigationActions
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme

/**
 * The app's dark theme over the window, in the idiom a window of this width gets: Touch below the
 * wide breakpoint, Pointer above it (panes as dialogs, since the capture draws no window insets).
 */
@Composable
internal fun UiAuditFrame(content: @Composable () -> Unit) {
    SharedMaterialTheme(darkTheme = true) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val host = if (maxWidth < LettaDimens.Pane.wideBreakpoint) {
                LettaHost.Touch
            } else {
                LettaHost.Pointer.copy(sheet = LettaPaneDefaults.Dialog)
            }
            ProvideLettaHost(host) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
            }
        }
    }
}

/** How the shell around a captured page is set: which panel section is lit, and what is open. */
internal data class UiAuditChrome(
    val title: String,
    val section: LensDestination? = null,
    val home: Boolean = false,
    /** The agent panel beside the page (wide windows from the sidebar breakpoint up). */
    val panelOpen: Boolean = true,
    /** The compact window's navigation drawer. */
    val drawerOpen: Boolean = false,
    /** A board mounted beside the page: canvas mode. */
    val board: CanvasId? = null,
    val emptyNavigation: Boolean = false,
    /** The page that shows; an app-wide one puts its Back column where the agent panel sits. */
    val page: ShellDestination? = null,
    /** The page is the Conversations page, which carries the archive filter the panel then leaves out. */
    val conversationsPage: Boolean = false,
)

/**
 * The shared workspace (rail, agent panel, header, lanes) around [page], as every host draws it,
 * with a small fleet so the rail and panel show what a person with agents sees.
 */
@Composable
internal fun UiAuditShell(chrome: UiAuditChrome, page: @Composable (Modifier) -> Unit) {
    val agents = if (chrome.emptyNavigation) emptyList() else AGENTS
    val state = LettaShellWorkspaceState(
        header = ShellWorkspaceHeaderState(
            title = chrome.title,
            sidebar = ShellSidebarControl(collapsed = !chrome.panelOpen, onToggle = {}),
        ),
        navigation = ShellWorkspaceNavigation(
            rail = ShellLibraryRailState(
                agents = agents,
                focus = ShellRailFocus(selectedAgentId = agents.firstOrNull()?.first),
                homeSelected = chrome.home,
            ),
            panel = ShellAgentPanelState(
                agent = ShellPanelAgent(name = agents.firstOrNull()?.second ?: "No agent", agentId = agents.firstOrNull()?.first),
                home = chrome.home,
                selectedSection = chrome.section,
                conversationsPage = chrome.conversationsPage,
                conversations = if (chrome.emptyNavigation) emptyList() else CONVERSATIONS,
                canvases = if (chrome.emptyNavigation) emptyList() else CANVASES,
            ),
            page = chrome.page,
        ),
        layout = ShellWorkspaceLayout(lanes = lanesFor(chrome.board), sidebarVisible = chrome.panelOpen),
    )
    val drawer = remember(chrome.drawerOpen) { ShellWorkspaceDrawer().apply { open = chrome.drawerOpen } }
    val host = LettaShellWorkspaceHost(
        actions = ShellWorkspaceNavigationActions(),
        slots = LettaShellWorkspaceSlots(main = page, agentCard = {}, sidePane = {}, overlays = {}),
        chrome = ShellWindowChrome.Inline,
        drawer = drawer,
        events = ShellWorkspaceEvents(),
    )
    LettaShellWorkspace(state, host, Modifier.fillMaxSize())
}

/** The default lanes without the host's side pane (the capture binds none), plus [board] beside the page. */
private fun lanesFor(board: CanvasId?): ShellLayoutConfig {
    val main = listOfNotNull(ModuleSlot(ShellViews.PAGE), board?.let { ModuleSlot(ShellViews.CANVAS, it.value) })
    val lanes = ShellLayoutConfig.Default.lanes + mapOf(ShellLanes.MAIN to main, ShellLanes.SIDE to emptyList())
    return ShellLayoutConfig.Default.copy(lanes = lanes)
}

private val AGENTS = listOf("agent-a" to "Ada", "agent-b" to "Planner", "agent-c" to "Scout")

private val CONVERSATIONS = listOf(
    ShellConversationRowModel(id = "c1", title = "Release train check-in", preview = "Three PRs are green and waiting", timeLabel = "2m"),
    ShellConversationRowModel(id = "c2", title = "Memory cleanup", preview = "I merged the duplicate persona notes", timeLabel = "1h"),
    ShellConversationRowModel(id = "c3", title = "Weekly report draft", preview = "Here is the outline for Friday", timeLabel = "Tue"),
)

private val CANVASES = listOf(ShellCanvasRowModel(id = CanvasId("board-roadmap"), title = "Roadmap board", timeLabel = "1h"))
