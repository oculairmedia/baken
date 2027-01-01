package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.data.objectverbs.binding.PinBinding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ca.oculair.baken.ui.shell.sidebar.ShellConversationRowModel
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.ui.shell.ShellNavDrawerActions
import ca.oculair.baken.ui.shell.ShellNavDrawerState
import ca.oculair.baken.ui.shell.rail.ShellAgentRailActions
import ca.oculair.baken.ui.shell.shortcuts.ShellShortcutBinding
import ca.oculair.baken.ui.shell.rail.ShellAgentRailState
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.collapsedRailEntries
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.data.lanes.ConversationLaneProjection
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.repository.api.SubagentParentScope
import ca.oculair.baken.data.shell.ShellDestination

internal object LettaShellWorkspaceTags {
    const val WORKSPACE = "shell-workspace"
    const val WIDE = "shell-workspace-wide"
    const val COMPACT = "shell-workspace-compact"
    const val INLINE_HEADER = "shell-workspace-inline-header"
    /** The compact inline window's minimal header, floating over the page. */
    const val FLOATING_HEADER = "shell-workspace-floating-header"
}

/**
 * The workspace's navigation: the agent rail (with its library), the focused agent's panel, the
 * conversation that is open ([openConversation], the parent of the background tasks a tasks module
 * lists; null while no conversation is open) and the [page] that shows (null when the host does not
 * say). App-wide pages use the space that would hold the agent panel. Both layouts use the same
 * history, with [canGoBack] and [canGoForward] reporting which steps are available.
 */
@Immutable
data class ShellWorkspaceNavigation(
    val rail: ShellLibraryRailState,
    val panel: ShellAgentPanelState,
    val openConversation: SubagentParentScope? = null,
    val page: ShellDestination? = null,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
)

/** What the rail and the panel ask the host to do. */
data class ShellWorkspaceNavigationActions(
    val rail: ShellAgentRailActions = ShellAgentRailActions(),
    val panel: ShellAgentPanelActions = ShellAgentPanelActions(),
    /** A press outside the expanded rail (the agent library) closes it. */
    val onRailDismiss: () -> Unit = {},
    /** Steps back through the workspace's history. */
    val onBack: () -> Unit = {},
    /** Retraces a step back through the workspace's history. */
    val onForward: () -> Unit = {},
)

/** How the workspace lays itself out. */
@Immutable
data class ShellWorkspaceLayout(
    /**
     * What the shell's lanes hold: the backend's stored layout config, which a host binds from its
     * [ShellLayoutController.lanes] collected as state so a saved layout redraws the shell at once.
     */
    val lanes: ShellLayoutConfig,
    /** The person's sidebar choice; below the layout's width rule the sidebar is removed anyway. */
    val sidebarVisible: Boolean = true,
    val reducedMotion: Boolean = false,
    /** Fold the rail and sidebar into the drawer whatever the width (the desktop's phone preview). */
    val forceCompact: Boolean = false,
    /**
     * The store [lanes] is read from ([ShellLayoutController.lanes]). The person's own layout toggles
     * in this workspace (Shared notes) edit this store, never whichever shell another window attached
     * to the process-wide port last. Null offers no such toggle.
     */
    val lanesStore: ShellLayoutConfigStore? = null,
)

/** Whether the compact window's navigation drawer is open; a host that opens it from its own chrome passes one in. */
@Stable
class ShellWorkspaceDrawer {
    var open: Boolean by mutableStateOf(false)
}

/**
 * Where the workspace header goes. [Inline] draws it at the top of the workspace (the browser);
 * [Hoisted] hands it to the host, which draws [ShellWorkspaceHeader] in its own title bar (the
 * desktop window, whose title bar is a sibling of the content).
 */
sealed interface ShellWindowChrome {
    data object Inline : ShellWindowChrome

    class Hoisted(val onHeader: (ShellWorkspaceHeaderState) -> Unit) : ShellWindowChrome
}

/**
 * The host's content inside the workspace. Every slot is required: a platform
 * binds each one, and an empty slot is a visible decision the parity gate (scripts/ci/parity_gates.py)
 * holds against its exemption list, never a silent default.
 */
class LettaShellWorkspaceSlots(
    /** The page beside the navigation (the shared shell pages). */
    val main: @Composable (Modifier) -> Unit,
    /** The model-and-context card under the agent's name in the panel. */
    val agentCard: @Composable () -> Unit,
    /** A pane after the page (desktop's background tasks). */
    val sidePane: @Composable () -> Unit,
    /** Drawn over the whole workspace (pickers, the palette, banners). */
    val overlays: @Composable () -> Unit,
)

/** Everything the workspace draws. */
@Immutable
data class LettaShellWorkspaceState(
    val header: ShellWorkspaceHeaderState,
    val navigation: ShellWorkspaceNavigation,
    val layout: ShellWorkspaceLayout,
)

/**
 * How the host takes part: its actions, its slots, where its header goes, the compact drawer's state
 * and its window events. All required: no platform inherits a fallback.
 */
class LettaShellWorkspaceHost(
    val actions: ShellWorkspaceNavigationActions,
    val slots: LettaShellWorkspaceSlots,
    val chrome: ShellWindowChrome,
    /** The compact drawer's state; the host owns it so its own chrome can open the drawer. */
    val drawer: ShellWorkspaceDrawer,
    val events: ShellWorkspaceEvents,
    val conversationLanes: ConversationLaneProjection? = null,
    val objectPins: PinBinding? = null,
)

/** The window events the workspace reports. */
class ShellWorkspaceEvents(
    /** The workspace's measured width in dp, for the host's layout reducer. */
    val onWidthChanged: (Float) -> Unit = {},
    /** The host's binding of the shared keymap; null leaves every chord to the focused field. */
    val shortcuts: ShellShortcutBinding? = null,
)

/** The drawer's view of the navigation: the rail's orbs (its library stays the wide rail's) and the panel. */
internal fun ShellWorkspaceNavigation.drawerState(): ShellNavDrawerState {
    return ShellNavDrawerState(
        rail = ShellAgentRailState(entries = collapsedRailEntries(rail.agents, rail.focus), homeSelected = rail.homeSelected),
        panel = panel,
    )
}

/** The navigation's actions with the drawer closing after every pick that leaves it. */
internal fun ShellWorkspaceNavigationActions.closing(drawer: ShellWorkspaceDrawer): ShellNavDrawerActions {
    val close = { drawer.open = false }
    return ShellNavDrawerActions(
        rail = rail.copy(
            onAgentSelected = rail.onAgentSelected.then(close),
            onHome = rail.onHome.then(close),
            onNewSession = rail.onNewSession.then(close),
            onAgentSettings = rail.onAgentSettings?.then(close),
        ),
        panel = panel.copy(
            onOpenSection = panel.onOpenSection.then(close),
            onOpenSettings = panel.onOpenSettings.then(close),
            onNewChat = panel.onNewChat.then(close),
            onEditAgent = panel.onEditAgent.then(close),
            onConversationSelected = panel.onConversationSelected.then(close),
            onOpenCanvas = panel.onOpenCanvas.then(close),
            onOpenCanvasInPane = panel.onOpenCanvasInPane?.then(close),
            onNewCanvas = panel.onNewCanvas?.then(close),
            onCanvasMounted = panel.onCanvasMounted.then(close),
        ),
    )
}

private fun (() -> Unit).then(after: () -> Unit): () -> Unit = {
    this()
    after()
}

private fun <T> ((T) -> Unit).then(after: () -> Unit): (T) -> Unit = { value ->
    this(value)
    after()
}

/** What each listed conversation is for, by its id; rows without a lane are left out. */
@Composable
internal fun rememberConversationPurposes(conversations: List<ShellConversationRowModel>) = remember(conversations) {
    conversations.mapNotNull { row -> row.lane?.let { row.id to it } }.toMap()
}
