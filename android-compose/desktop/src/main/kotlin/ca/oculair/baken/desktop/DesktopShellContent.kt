package ca.oculair.baken.desktop
import ca.oculair.baken.data.repository.api.dismissAction
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.ui.shell.execution.ProvidePairedExecution
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import ca.oculair.baken.data.clientstore.compactionDismissals
import ca.oculair.baken.desktop.chat.observeStop
import androidx.compose.runtime.rememberUpdatedState
import ca.oculair.baken.data.chat.runtime.ConversationListGroups
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.ui.shell.shortcuts.ShortcutActions
import ca.oculair.baken.ui.shell.shortcuts.ShellShortcutBinding
import ca.oculair.baken.ui.shell.shortcuts.ShortcutPlatform
import ca.oculair.baken.ui.shell.shortcuts.ShortcutLists
import ca.oculair.baken.ui.shell.shortcuts.ShortcutStepping
import ca.oculair.baken.ui.shell.shortcuts.WorkspaceShortcuts
import ca.oculair.baken.ui.shell.shortcuts.handleShortcut
import ca.oculair.baken.data.desktopshell.ShellLayoutEvent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.plugin.view.PluginViewsModel
import ca.oculair.baken.data.plugin.view.ViewPlatform
import ca.oculair.baken.desktop.phone.LocalDesktopPhone
import ca.oculair.baken.desktop.runtime.DesktopLocalRuntimeHost
import ca.oculair.baken.data.node.core.resetCoreIdentity
import ca.oculair.baken.desktop.security.DesktopIrohIdentity
import ca.oculair.baken.pluginview.ProvidePluginViews
import ca.oculair.baken.pluginview.WebViewPluginViewHost
import ca.oculair.baken.ui.chat.subagents.BackgroundTasksSidePane
import ca.oculair.baken.ui.chat.subagents.rosterOpener
import ca.oculair.baken.ui.host.OverlayWhile
import ca.oculair.baken.ui.notify.LocalAttentionPrefs
import ca.oculair.baken.ui.shell.UndoDeleteOverlay
import ca.oculair.baken.ui.shell.workspace.openSearchHit
import ca.oculair.baken.ui.shell.rail.ShellAgentRailActions
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceSlots
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.LocalShellTaskRegistry
import ca.oculair.baken.ui.shell.workspace.LocalShellPairing
import ca.oculair.baken.ui.shell.workspace.ShellWindowChrome
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceDrawer
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceEvents
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigation
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceNavigationActions
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceOverlayData
import ca.oculair.baken.ui.text.PlainContextMenus
import ca.oculair.baken.ui.text.nativeContextMenusActive
import ca.oculair.baken.ui.shell.sidebar.ShellChatOptionsActions
import ca.oculair.baken.ui.window.rememberDesktopFileDialogs
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.shell.pages.plugins.ProvidePluginToolPresenters
import ca.oculair.baken.ui.context.FocusedAgentContextCard
import dev.nucleusframework.core.runtime.Platform
@Composable
private fun ShellPluginViews(pluginViews: PluginViewsModel?, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val host = remember(scope) { WebViewPluginViewHost(scope) }
    ProvidePluginToolPresenters(pluginViews) {
        ProvidePluginViews(pluginViews, host, canvasId = "", platform = ViewPlatform.DESKTOP, content = content)
    }
}
@Composable
internal fun DesktopShellWindowContent(context: DesktopShellContext, frame: DesktopShellFrame, header: DesktopShellHeader) {
    val layout = context.core.layout
    val phone = LocalDesktopPhone.current
    val drawer = phone?.drawer ?: remember { ShellWorkspaceDrawer() }
    val deleteBehavior by context.core.chatController.deleteBehavior.collectAsState()
    val deleteBehaviorState = rememberUpdatedState(deleteBehavior)
    val fontScaleSetter = rememberUpdatedState(LocalDesktopChatFontScaleSetter.current)
    val hoistedHeader = rememberUpdatedState(header.onHoisted)
    val shortcuts = rememberDesktopShortcuts(context, frame)
    val dialogs = rememberDesktopFileDialogs()
    val onWindowWidthChanged: (Float) -> Unit = { if (phone == null) layout.controller.dispatch(ShellLayoutEvent.WindowWidthChanged(it)) }
    ProvidePairedExecution(context.core.iroh.transport.takeIf { shouldBindIrohTransport(context.core.bootstrap.activeConfig) },
        LocalDesktopPermissionModeSettings provides context.core.bootstrap.dataBindings.permissionModeSettings,
        LocalAttentionPrefs provides context.core.attentionPrefs,
        ca.oculair.baken.ui.runtime.LocalAgentDefaults provides context.core.agentDefaults,
        LocalReducedMotion provides layout.reducedMotion,
        LocalShellTaskRegistry provides context.panels.subagents.repository,
        LocalShellPairing provides desktopPairingBindings(context, frame),
        ca.oculair.baken.ui.shell.workspace.LocalSharedNotebooks provides context.core.bootstrap.dataBindings.sharedNotebooks,
    ) {
        val stop = context.core.chatController.observeStop(frame.chatState.selectedConversation).collectAsState().value
        val focus = frame.contextFocus()
        val busy = ca.oculair.baken.ui.context.replyActive(focus.turnRunning, stop, false)
        ca.oculair.baken.ui.context.ProvideChatCompaction(
            rememberDesktopContextCard(context).deps, focus.copy(turnRunning = busy),
            remember(context.core.iroh.transport) { compactionDismissals(context.core.iroh.transport) }) {
            PlainContextMenus(enabled = Platform.Current == Platform.Windows && !nativeContextMenusActive()) {
                ShellPluginViews(context.core.bootstrap.dataBindings.pluginViews) {
                LettaShellWorkspace(
                    state = LettaShellWorkspaceState(
                        header = header.state,
                        navigation = desktopWorkspaceNavigation(context, frame),
                        layout = layout.controller.workspaceLayout(layout.reducedMotion, forceCompact = phone != null),
                    ),
                    secretChannel = context.core.iroh.transport.takeIf { shouldBindIrohTransport(context.core.bootstrap.activeConfig) },
                    mailboxRpc = context.core.bootstrap.dataBindings.modelControlRpc,
                    host = ca.oculair.baken.ui.shell.workspace.rememberShellWorkspaceHost(
                        frame,
                        listOf(
                            context.core, frame.chatState.sessionGraphId, drawer, deleteBehavior, dialogs,
                            context.core.chatController.conversationMarks.markerChoices,
                        ),
                    ) { currentFrame ->
                        val chatOptions = context.desktopChatOptionsActions(dialogs) { fontScaleSetter.value(it) }
                        LettaShellWorkspaceHost(
                            desktopWorkspaceActions(context, currentFrame, deleteBehaviorState, chatOptions),
                            desktopWorkspaceSlots(context, currentFrame),
                            ShellWindowChrome.Hoisted { hoistedHeader.value(it) },
                            drawer, ShellWorkspaceEvents(onWindowWidthChanged, shortcuts),
                            conversationLanes = context.core.sessionGraph.value.conversationLanes,
                            objectPins = context.panels.libraries.home.objectPins)
                    },
                )
            }
        } }
    }
}
@Composable
private fun rememberDesktopShortcuts(context: DesktopShellContext, frame: DesktopShellFrame): ShellShortcutBinding {
    val layout = context.core.layout.controller
    val management = context.core.chatController.conversationManagement
    val pinned by management.pinnedConversationIds.collectAsState()
    val settled by context.core.chatController.conversationMarks.settled.collectAsState()
    val conversationIds = remember(frame.lists.agentConversations, pinned, settled) {
        desktopConversationOrder(frame.lists.agentConversations, ConversationListGroups(pinned, settled))
    }
    val currentConversation by rememberUpdatedState(frame.chatState.selectedConversationId)
    val agentIds by rememberUpdatedState(frame.focus.railAgents.map { it.first })
    val currentAgent by rememberUpdatedState(frame.focus.selectedAgentId)
    val actions = ShortcutActions(
        overlays = context.overlays,
        navigate = { destination -> context.navigator.navigate(destination) },
        toggleSidebar = { layout.dispatch(ShellLayoutEvent.ToggleSidebar) },
        lists = ShortcutLists(
            conversations = ShortcutStepping(
                ids = { conversationIds },
                current = { currentConversation },
                open = { context.router.openConversation(ConversationId(it)) },
            ),
            agents = ShortcutStepping(
                ids = { agentIds },
                current = { currentAgent },
                open = { context.router.openAgent(AgentId(it)) },
            ),
        ),
    )
    val latest = rememberUpdatedState(actions)
    return remember { ShellShortcutBinding(ShortcutPlatform.Desktop, WorkspaceShortcuts) { id -> handleShortcut(id, latest.value) } }
}
private fun desktopWorkspaceSlots(context: DesktopShellContext, frame: State<DesktopShellFrame>) = LettaShellWorkspaceSlots(
    main = { modifier -> Row(modifier) { DesktopShellMainPane(context, frame.value) } },
    agentCard = {
        val currentFrame = frame.value
        val window = rememberDesktopContextWindow(context, currentFrame)
        val contextCard = rememberDesktopContextCard(context)
        FocusedAgentContextCard(contextCard, currentFrame.contextFocus(), window, currentFrame.chatState.composerModelLabel)
    },
    sidePane = { DesktopShellBackgroundTasks(context, frame.value) },
    overlays = {
        ca.oculair.baken.ui.canvas.library.CanvasLibraryNotice(context.core.canvasShell.library)
        DesktopShellOverlays(context, frame.value)
    },
)
@Composable
private fun desktopWorkspaceNavigation(context: DesktopShellContext, frame: DesktopShellFrame): ShellWorkspaceNavigation {
    val navigator = context.navigator
    val focus = frame.focus
    val recents = rememberRecentRailAgents(context, frame)
    return ShellWorkspaceNavigation(
        rail = ShellLibraryRailState(
            agents = recents.agents,
            focus = ShellRailFocus(
                selectedAgentId = focus.selectedAgentId,
                activityByAgentId = focus.railActivityByAgentId,
                thinkingAgentId = frame.activity.thinkingAgentId,
                avatarStyleByAgentId = focus.avatarStyleByAgentId,
                identityByAgentId = focus.identityByAgentId,
            ),
            expanded = navigator.railExpanded,
            homeSelected = navigator.selectedDestination == DesktopDestination.Home,
        ),
        panel = desktopSidebarPanelState(navigator, frame, rememberDesktopSidebarInputs(context, frame)),
        openConversation = subagentParentScope(frame.chatState.selectedConversation?.agentId, frame.chatState.selectedConversationId),
        page = navigator.page,
        canGoBack = navigator.navigationHistory.canGoBack,
        canGoForward = navigator.navigationHistory.canGoForward,
    )
}
@Composable
private fun rememberDesktopSidebarInputs(context: DesktopShellContext, frame: DesktopShellFrame): DesktopSidebarInputs {
    val chatController = context.core.chatController
    val management = chatController.conversationManagement
    val canvasShell = context.core.canvasShell
    val canvasLibraryState = canvasShell.library.state.collectAsState().value
    return DesktopSidebarInputs(
        marks = DesktopSidebarMarks(
            deletingIds = chatController.deletingConversationIds.collectAsState().value,
            pinnedIds = management.pinnedConversationIds.collectAsState().value,
            parentIds = management.conversationParents.collectAsState().value,
            settledIds = chatController.conversationMarks.settled.collectAsState().value,
            markers = chatController.conversationMarks.markers.collectAsState().value,
        ),
        canvases = canvasLibraryState.documents,
        archivedCanvasIds = canvasLibraryState.archived,
        activeCanvasId = canvasShell.activeSession?.canvasId,
        chatOptions = ca.oculair.baken.ui.shell.sidebar.shellChatOptionsState(
            display = chatController.conversationMarks.displayOptions.collectAsState().value,
            fontScale = LocalDesktopChatFontScale.current,
            autoPin = chatController.conversationMarks.autoPinNewChats.collectAsState().value,
            hasChat = frame.chatState.selectedConversationId != null,
        ),
    )
}
private fun desktopWorkspaceActions(
    context: DesktopShellContext,
    frame: androidx.compose.runtime.State<DesktopShellFrame>,
    deleteBehavior: androidx.compose.runtime.State<ca.oculair.baken.data.chat.runtime.ConversationDeleteBehavior>,
    chatOptions: ShellChatOptionsActions,
): ShellWorkspaceNavigationActions {
    val navigator = context.navigator
    return ShellWorkspaceNavigationActions(
        rail = ShellAgentRailActions(
            onHome = { navigator.navigate(DesktopDestination.Home) },
            onAgentSelected = { agentId ->
                navigator.railExpanded = false
                context.router.openAgent(AgentId(agentId))
            },
            onNewSession = { context.overlays.newConversation = true },
            onAgentSettings = { navigator.editAgentId = AgentId(it) },
        ),
        panel = desktopSidebarActions(context, frame, deleteBehavior.value, chatOptions),
        onRailDismiss = { navigator.railExpanded = false },
        onBack = { context.router.back() },
        onForward = { context.router.forward() },
    )
}
@Composable
private fun DesktopShellBackgroundTasks(context: DesktopShellContext, frame: DesktopShellFrame) {
    if (!context.navigator.showBackgroundTasks || context.panels.subagents.repository == null) return
    BackgroundTasksSidePane(
        subagents = frame.lists.subagentsWithHistory,
        onClose = { context.navigator.showBackgroundTasks = false },
        onOpenConversation = frame.subagentViews?.holder?.rosterOpener(context.navigator::showChat),
        dismissTask = context.panels.subagents.repository?.dismissAction(
            subagentParentScope(frame.chatState.selectedConversation?.agentId, frame.chatState.selectedConversationId)),
    )
}
@Composable
private fun DesktopShellOverlays(context: DesktopShellContext, frame: DesktopShellFrame) {
    val core = context.core
    val diagnosticCore = LocalDesktopCoreIdentity.current
    DesktopAppOverlays(
        visibility = context.overlays,
        data = DesktopOverlayData(
            workspace = ShellWorkspaceOverlayData(
                searchSources = frame.lists.search,
                railAgents = frame.focus.railAgents,
                rosterAgents = frame.focus.rosterAgents,
                avatarStyleByAgentId = frame.focus.avatarStyleByAgentId,
                isDragActive = context.imageIntake.isDragActive.value,
            ),
        ),
        actions = createDesktopOverlayActions(
            CreateDesktopOverlayActionsParams(
                onOpenAgent = { context.router.openAgent(AgentId(it)) },
                onNewCanvas = { core.canvasShell.createNew(frame.focus.selectedAgentId) },
                onOpenSearchHit = { context.router.openSearchHit(it) },
                onNewAgent = context.navigator::openNewAgent,
                onIrohIdentityReset = {
                    core.chatScope.resetCoreIdentity(diagnosticCore) {
                        DesktopIrohIdentity.reset()
                        core.bootstrap.applyConfig(core.bootstrap.activeConfig)
                    }
                },
            ),
        ),
    )
    val runtimeBanner = DesktopLocalRuntimeHost.appServer.health.collectAsState().value.runtimeBanner()
    OverlayWhile(runtimeBanner, key = runtimeBanner?.let { "${it.message}|${it.action?.label}" })
    val chat = core.chatController
    val offer = chat.deletionUndo.pending.collectAsState().value
    UndoDeleteOverlay(offer?.undoKey(), offer?.behavior, { offer?.let(chat::undoDeleteConversation) }) {
        offer?.let { chat.deletionUndo.clear(it.conversationId) }
    }
}
