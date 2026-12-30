package ca.oculair.baken.ui.navigation
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ca.oculair.baken.data.agents.RecentAgents
import ca.oculair.baken.data.desktopshell.ShellLayoutEvent
import ca.oculair.baken.data.chat.runtime.ConversationSummary
import ca.oculair.baken.data.lanes.ConversationLaneProjection
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.feature.chat.screen.SharedNavDrawerViewModel
import ca.oculair.baken.feature.chat.screen.WorkspaceChatStoreOwner
import ca.oculair.baken.feature.chat.screen.WorkspaceChatPanel
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.screens.pairing.PairingViewModel
import ca.oculair.baken.ui.shell.workspace.ProvideShellPairing
import ca.oculair.baken.ui.shell.ShellDrawerConversations
import ca.oculair.baken.ui.shell.ShellDrawerLibrary
import ca.oculair.baken.ui.shell.ReportShellFirstUsable
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.ui.shell.pages.ShellHomeBackendFleetEffect
import ca.oculair.baken.ui.shell.pages.ShellLibraryControllers
import ca.oculair.baken.ui.shell.pages.rememberShellLibraryControllers
import ca.oculair.baken.ui.shell.rememberShellWorkspaceState
import ca.oculair.baken.ui.shell.shortcuts.ShellShortcutBinding
import ca.oculair.baken.ui.shell.shortcuts.ShellShortcutId
import ca.oculair.baken.ui.shell.shortcuts.ShortcutActions
import ca.oculair.baken.ui.shell.shortcuts.ShortcutLists
import ca.oculair.baken.ui.shell.shortcuts.ShortcutPlatform
import ca.oculair.baken.ui.shell.shortcuts.ShortcutStepping
import ca.oculair.baken.ui.shell.shortcuts.WorkspaceShortcuts
import ca.oculair.baken.ui.shell.shortcuts.handleShortcut
import ca.oculair.baken.ui.settings.rememberUnifiedSearchOptions
import ca.oculair.baken.ui.shell.workspace.fleetSearchSources
import ca.oculair.baken.ui.shell.workspace.fleetTabFor
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceSlots
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.ShellLayoutController
import ca.oculair.baken.ui.shell.workspace.ShellWindowChrome
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceDrawer
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceEvents
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderBinding
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceLayout
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigation
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigationActions
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceSearch
import ca.oculair.baken.ui.shell.workspace.rememberShellLayoutController
import ca.oculair.baken.ui.shell.workspace.rememberShellWorkspaceHeader
import ca.oculair.baken.ui.shell.workspace.workspaceNavigation
import ca.oculair.baken.ui.shell.workspace.workspaceNavigationActions
import ca.oculair.baken.ui.theme.rememberReducedMotionEnabled
import kotlin.time.Clock
internal class AndroidShellExits(
    val openCanvas: (agentId: String?, conversationId: String?, shareRecipient: String?) -> Unit,
    val openCanvasById: (canvasId: String) -> Unit,
    val settings: ca.oculair.baken.ui.screens.config.SettingsDestinations,
)
internal class WorkspaceShell(
    val config: LettaConfig?,
    val workspace: ShellWorkspaceState,
    val port: AndroidShellChatPort,
    val drawerModel: SharedNavDrawerViewModel,
    val layout: ShellLayoutController,
    val drawer: ShellWorkspaceDrawer,
    val exits: AndroidShellExits,
    val chatPanel: MutableState<WorkspaceChatPanel?>,
    val controllers: ShellLibraryControllers,
    val roster: HomeRoster = HomeRoster.Pending,
) {
    val navigator = ShellWorkspaceNavigator(workspace, port)
    val sourceReady = drawerModel.sources.sessions.currentGraph.value.let {
        workspace.sourceKey == AndroidShellChatPort.sourceKey(it) && workspace.sourceGeneration == it.id
    }
}
@Composable
internal fun AndroidShellWorkspace(start: ShellDestination, config: LettaConfig?, exits: AndroidShellExits, launch: AndroidShellLaunch) {
    val drawerModel: SharedNavDrawerViewModel = hiltViewModel()
    val observedAgents by drawerModel.agents.collectAsStateWithLifecycle()
    val observedFleet by drawerModel.fleet.collectAsStateWithLifecycle()
    val graph by drawerModel.sources.sessions.currentGraph.collectAsStateWithLifecycle()
    val source = remember(graph, config) { AndroidShellChatPort.sourceKey(graph, config) }
    val bound = source == AndroidShellChatPort.sourceKey(graph)
    val agents = observedAgents.takeIf { bound }.orEmpty()
    val fleet = observedFleet.takeIf { bound }.orEmpty()
    val workspace = rememberShellWorkspaceState(start)
    if (!WorkspaceChatStoreOwner.claimOwner(drawerModel, workspace, LocalContext.current, ready = bound)) return
    val latestFleet by rememberUpdatedState(fleet)
    val latestAgents by rememberUpdatedState(agents)
    val port = remember(workspace) {
        AndroidShellChatPort(workspace, { latestFleet }, { latestAgents.map { it.id } },
            isCurrentOwner = { WorkspaceChatStoreOwner.isCurrentOwner(drawerModel, workspace) },
            onOpening = { WorkspaceChatStoreOwner.retain(workspace, it.toRoute(), drawerModel) })
    }
    launch.BindFocus(workspace, graph, source) { bindAndroidFocus(workspace, graph, source, port, drawerModel, config, it) }
    val sources = drawerModel.sources
    val roster by androidx.compose.runtime.key(graph.id, bound) {
        androidx.compose.runtime.produceState<HomeRoster>(HomeRoster.Pending) {
            if (bound) {
                homeRoster(graph.channelTransport.state, graph.agentRepository::refreshAgents).collect { value = it }
            }
        }
    }
    val shell = WorkspaceShell(
        roster = roster,
        config = config, workspace = workspace, port = port, drawerModel = drawerModel,
        layout = rememberShellLayoutController(config, sources.library.settings),
        drawer = remember { ShellWorkspaceDrawer() },
        exits = exits, chatPanel = remember { mutableStateOf(null) },
        controllers = rememberShellLibraryControllers(sources.sessions, sources.library, androidx.compose.runtime.rememberCoroutineScope()),
    )
    // Before the early return, so the one reporter outlives the waiting page's swap to the workspace.
    ReportShellFirstUsable(workspace.destination, rememberAndroidConnection(shell), shell.sourceReady) {
        Telemetry.event("FirstUsable", "drawn", "reason" attr it.name)
    }
    if (!shell.sourceReady) return AndroidShellPage(shell, androidx.compose.ui.Modifier)
    LaunchedEffect(agents) { workspace.rosterChanged(agents.map { it.id }) }
    LaunchedEffect(graph.id) { drawerModel.refresh(workspace.focusedAgentId) }
    LaunchedEffect(shell.drawer.open, workspace.focusedAgentId) { if (shell.drawer.open) drawerModel.refresh(workspace.focusedAgentId) }
    AndroidShellLaunchEffect(shell, launch)
    ShellHomeBackendFleetEffect(shell.controllers.home, fleet, agents)
    val context = LocalContext.current
    LaunchedEffect(drawerModel) { drawerModel.failures.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
    BackHandler(enabled = shell.drawer.open || workspace.page != ShellDestination.Home) {
        if (shell.drawer.open) shell.drawer.open = false else workspace.navigate(ShellDestination.Home)
    }
    val pairing: PairingViewModel = hiltViewModel()
    val choices by pairing.agents.collectAsStateWithLifecycle()
    val bindings = remember(pairing, context, choices, workspace) {
        pairing.installAndPair(context, choices) { workspace.navigate(ShellDestination.Home) }
    }
    ProvideShellPairing(bindings) {
        LettaShellWorkspace(
            state = androidState(shell, agents, fleet),
            host = androidHost(shell, agents, graph.conversationLanes),
            mailboxRpc = sources.dreamingRpc,
        )
    }
}
@Composable
private fun androidState(shell: WorkspaceShell, agents: List<Agent>, fleet: List<Conversation>): LettaShellWorkspaceState {
    val header = rememberShellWorkspaceHeader(
        ShellWorkspaceHeaderBinding(
            navigator = shell.navigator,
            layout = shell.layout,
            search = ShellWorkspaceSearch(shell.controllers.home, fleetSearchSources(agents, fleet, shell.workspace.focusedAgentId)
                .copy(settings = rememberUnifiedSearchOptions(shell.config, shell.exits.settings.onProviders))),
            tabFor = fleetTabFor(fleet),
        ),
    )
    return LettaShellWorkspaceState(
        header = header,
        navigation = rememberAndroidNavigation(shell, agents),
        layout = ShellWorkspaceLayout(
            lanes = shell.layout.lanes.config.collectAsStateWithLifecycle().value,
            sidebarVisible = shell.layout.state.isSidebarVisible,
            reducedMotion = rememberReducedMotionEnabled(),
            lanesStore = shell.layout.lanes,
        ),
    )
}
@Composable
private fun androidHost(shell: WorkspaceShell, agents: List<Agent>, lanes: ConversationLaneProjection?) = LettaShellWorkspaceHost(
    actions = androidNavigationActions(shell),
    slots = androidSlots(shell, agents),
    chrome = ShellWindowChrome.Inline,
    drawer = shell.drawer,
    conversationLanes = lanes,
    objectPins = shell.controllers.home.objectPins,
    events = ShellWorkspaceEvents(
        onWidthChanged = { shell.layout.dispatch(ShellLayoutEvent.WindowWidthChanged(it)) },
        shortcuts = rememberAndroidShortcuts(shell, agents),
    ),
)
private fun androidSlots(shell: WorkspaceShell, agents: List<Agent>) = LettaShellWorkspaceSlots(
    main = { modifier -> AndroidShellPage(shell, modifier) },
    agentCard = { shell.chatPanel.value?.agentCard?.invoke() },
    sidePane = { AndroidBackgroundTasks(shell) },
    overlays = { AndroidShellOverlays(shell, agents) },
)
@Composable
private fun rememberAndroidNavigation(shell: WorkspaceShell, agents: List<Agent>): ShellWorkspaceNavigation {
    val model = shell.drawerModel
    val focused = shell.workspace.focusedAgentId
    val conversations by remember(focused) { focused?.let(model::conversationsOf) ?: kotlinx.coroutines.flow.flowOf(emptyList()) }
        .collectAsStateWithLifecycle(emptyList())
    val drawer = ShellDrawerConversations(
        conversations = conversations,
        archiveFilter = model.archiveFilter.collectAsStateWithLifecycle().value,
        pinnedIds = model.pinnedConversationIds.collectAsStateWithLifecycle().value,
        parentIds = model.conversationParents.collectAsStateWithLifecycle().value,
        settledIds = model.settledConversationIds.collectAsStateWithLifecycle().value,
        markers = model.conversationMarkers.collectAsStateWithLifecycle().value,
    )
    val library = ShellDrawerLibrary(
        identities = LocalMascotRegistry.current.identities.toMap(),
        chatOptions = shell.chatPanel.value?.chatOptions,
        canvases = model.canvases.collectAsStateWithLifecycle().value,
        pinnedAgentIds = model.pinnedAgentIds.collectAsStateWithLifecycle().value,
        agentLastActiveAt = RecentAgents.merge(model.agentActivity.collectAsStateWithLifecycle().value, RecentAgents.lastActiveAt(agents)),
    )
    val now = remember(shell.drawer.open) { Clock.System.now() }
    return shell.workspace.workspaceNavigation(agents.map { it.id.value to it.name }, now, drawer, library)
}
private fun androidNavigationActions(shell: WorkspaceShell): ShellWorkspaceNavigationActions {
    val base = shell.navigator.workspaceNavigationActions()
    val model = shell.drawerModel
    val agent = { checkNotNull(shell.workspace.focusedAgentId) }
    return base.copy(
        panel = base.panel.copy(
            onArchiveFilterChange = model::setArchiveFilter,
            onArchiveConversation = { id, archived -> model.setConversationArchived(ConversationId(id), agent(), archived) },
            onDeleteConversation = { id -> model.deleteConversation(ConversationId(id), agent()) },
            deleteBehavior = model.deleteBehavior,
            onRenameConversation = { id, title ->
                model.renameConversation(ConversationId(id), agent(), ConversationSummary(title))
            },
            onPinConversation = { id, pinned -> model.setConversationPinned(ConversationId(id), pinned) },
            onOpenCanvas = { canvasId -> shell.exits.openCanvasById(canvasId.value) },
            // A board of its own for the focused agent, opened on its page as before.
            onNewCanvas = { shell.exits.openCanvas(shell.workspace.focusedAgentId?.value, null, null) },
            conversationMarks = model.conversationMarkActions,
            chatOptions = shell.chatPanel.value?.chatOptionsActions ?: base.panel.chatOptions,
        ),
    )
}
@Composable
private fun rememberAndroidShortcuts(shell: WorkspaceShell, agents: List<Agent>): ShellShortcutBinding {
    val latestAgents by rememberUpdatedState(agents)
    return remember(shell.workspace, shell.port) {
        val actions = ShortcutActions(
            overlays = shell.workspace.overlays,
            navigate = shell.workspace::navigate,
            toggleSidebar = { shell.layout.dispatch(ShellLayoutEvent.ToggleSidebar) },
            lists = ShortcutLists(
                conversations = ShortcutStepping(
                    ids = { shell.port.conversations().map { it.id.value } },
                    current = { shell.workspace.selectedConversationId?.value },
                    open = { shell.navigator.openConversation(ConversationId(it)) },
                ),
                agents = ShortcutStepping(
                    ids = { latestAgents.map { it.id.value } },
                    current = { shell.workspace.focusedAgentId?.value },
                    open = { shell.navigator.openAgent(AgentId(it)) },
                ),
            ),
        )
        ShellShortcutBinding(ShortcutPlatform.Android, WorkspaceShortcuts - ShellShortcutId.Rename) { id ->
            handleShortcut(id, actions)
        }
    }
}
