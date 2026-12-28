package ca.oculair.baken.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import ca.oculair.baken.data.chat.runtime.displayTitle
import ca.oculair.baken.data.desktopshell.ConversationTabsState
import ca.oculair.baken.data.desktopshell.ShellLayoutEvent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.FocusAvailability
import ca.oculair.baken.data.shell.ShellConversationRef
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.shell.projectFocus
import ca.oculair.baken.desktop.chat.DesktopChatSurfaceState
import ca.oculair.baken.desktop.chat.DesktopConversationSummary
import ca.oculair.baken.desktop.data.defaultDesktopLettaConfig
import ca.oculair.baken.desktop.pairing.DesktopFirstOpenPorts
import ca.oculair.baken.desktop.runtime.installDesktopMemoryPressure
import ca.oculair.baken.desktop.workspace.DesktopWorkspaceFileViewerHost
import ca.oculair.baken.ui.canvas.boards.ProvideCanvasHostWithBoards
import ca.oculair.baken.ui.chat.surface.timeline.LocalTimelineListProbe
import ca.oculair.baken.ui.components.tabs.LettaTab
import ca.oculair.baken.ui.diagnostics.LocalDrawAttributionOff
import ca.oculair.baken.ui.pairing.journey.FirstOpenGate
import ca.oculair.baken.ui.perf.PerfTargets
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.perf.PerfTranscript
import ca.oculair.baken.ui.perf.UnattendedPerfRun
import ca.oculair.baken.ui.shell.header.SearchSlot
import ca.oculair.baken.ui.shell.header.ShellSearchContext
import ca.oculair.baken.ui.shell.header.rememberShellSearchSlot
import ca.oculair.baken.ui.shell.rememberShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.ShellConversationTabs
import ca.oculair.baken.ui.shell.workspace.ShellSidebarControl
import ca.oculair.baken.ui.shell.workspace.ShellSidebarOverflow
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.shell.workspace.openSearchHit
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.application.NucleusWindow
import kotlinx.coroutines.flow.MutableStateFlow

/** Application-scoped inputs the desktop shell composes over. */
internal data class DesktopAppShellBindings(
    val nucleusApplicationScope: NucleusApplicationScope,
    val window: NucleusWindow,
    val deepLinks: MutableStateFlow<DesktopDeepLinkRequest?>,
    val quickQuery: DesktopQuickQueryCoordinator,
)

/** The workspace header's state, and where the window's title bar takes it. */
internal class DesktopShellHeader(
    val state: ShellWorkspaceHeaderState,
    val onHoisted: (ShellWorkspaceHeaderState) -> Unit,
)

/** Assemble desktop services, workspace state, effects, window content and header chrome. */
@Composable
internal fun LettaDesktopApp(
    shell: DesktopAppShellBindings,
    onActiveTitleChange: (String) -> Unit = {},
    onHeaderChromeChange: (ShellWorkspaceHeaderState) -> Unit = {},
) = ca.oculair.baken.ui.window.desktop.DesktopWindowCapabilities {
    DisposableEffect(Unit) { installDesktopMemoryPressure().let { onDispose(it::close) } }
    // Journey 1 (letta-mobile-fdkd9): a desktop that never chose a backend opens on Welcome.
    val store = desktopConfigStore
    FirstOpenGate(remember { DesktopFirstOpenPorts(store.hasChosen, store::save, defaultDesktopLettaConfig()) }) {
    val navigator = rememberShellWorkspaceState(ShellDestination.Home)
    val context = rememberDesktopShellContext(shell, navigator)
    val chatState = context.chatState.value
    val frame = rememberDesktopShellFrame(context, chatState)
    DesktopShellEffects(context, frame)
    DesktopShellRoutingEffects(context, frame, onActiveTitleChange)
    val current = rememberUpdatedState(context) // the shell replaces its services while the session runs
    val perfRun = remember { UnattendedPerfRun.fromSystemProperty() }
    val mascotRegistry = LocalMascotRegistry.current
    LaunchedEffect(perfRun) {
        if (perfRun.diagnostic) {
            val agent = PerfTranscript.AGENT_ID
            mascotRegistry.update(mapOf(agent to MascotIdentity.seeded(agent)))
        }
        perfRun.runIfRequested(PerfTargets({ c, m -> current.value.core.chatController.presentLocalTranscript(c, m) },
            { current.value.navigator.navigate(it) }, { current.value.shell.nucleusApplicationScope.exitApplication() },
            { current.value.core.chatController.presentPerfWorkingTurn() }))
    }
    val workingDirectory = context.core.chatController.workingDirectory.current.collectAsState().value?.path
    DesktopMaterialTheme {
        val canvasShell = context.core.canvasShell
        ProvideCanvasHostWithBoards(canvasShell.viewers, canvasShell.boards, canvasShell.picker, pane = canvasShell) {
            DesktopWorkspaceFileViewerHost(context.core.chatScope, workingDirectory) {
                // Boards register where the canvas_* tools look and open by id for canvas modules; the header hoists into the title bar.
                val header = DesktopShellHeader(rememberDesktopShellHeader(context, frame), onHeaderChromeChange)
                CompositionLocalProvider(LocalTimelineListProbe provides perfRun.timelineProbe,
                    LocalDrawAttributionOff provides perfRun.disabledDrawCandidates,
                ) {
                    DesktopShellWindowContent(context, frame, header, perfRun.drawProbe)
                }
            }
        }
    }
} }

/**
 * The workspace header's state: the identity block, sidebar toggle and overflow, the tab strip, and
 * the shared shell search slot (letta-mobile-ckmub.3.5), which searches Home in place while Home shows.
 */
@Composable
private fun rememberDesktopShellHeader(context: DesktopShellContext, frame: DesktopShellFrame): ShellWorkspaceHeaderState {
    val layout = context.core.layout
    val identity = desktopHeaderIdentity(context, frame)
    return ShellWorkspaceHeaderState(
        title = desktopActiveTitle(context.navigator.selectedDestination,
            frame.chatState.conversations.firstOrNull { it.id == context.navigator.selectedConversationId?.value }?.title),
        identity = identity.state,
        identityActions = identity.actions,
        sidebar = ShellSidebarControl(
            collapsed = !layout.controller.state.isSidebarVisible,
            onToggle = { layout.controller.dispatch(ShellLayoutEvent.ToggleSidebar) },
            focusRequester = layout.sidebarToggleFocusRequester,
            overflow = desktopSidebarOverflow(context, frame),
        ),
        search = rememberDesktopShellSearch(context, frame),
        tabs = ShellConversationTabs(
            tabs = rememberOpenTabs(context.navigator.tabs, frame.chatState.conversations, context.navigator),
            activeKey = context.navigator.selectedConversationId?.value,
            actions = desktopTabActions(context, frame),
        ),
    )
}

/**
 * The shared header search over this window's unified search sources (conversations, message text,
 * roster, canvases). "Filter to this agent" starts on only while a chat is the page.
 */
@Composable
private fun rememberDesktopShellSearch(context: DesktopShellContext, frame: DesktopShellFrame): SearchSlot {
    val destination = context.navigator.selectedDestination
    return rememberShellSearchSlot(
        home = context.panels.libraries.home,
        context = ShellSearchContext(
            onHome = destination == DesktopDestination.Home,
            inChat = destination == DesktopDestination.Conversations,
        ),
        sources = frame.lists.search,
        onOpen = { hit -> context.router.openSearchHit(hit, context::openCanvas) },
    )
}

@Composable
private fun desktopHeaderIdentity(context: DesktopShellContext, frame: DesktopShellFrame): DesktopHeaderIdentity =
    DesktopNowActiveBarHost(
        chatController = context.core.chatController,
        chatState = frame.chatState,
        ownerConversationId = context.navigator.selectedConversationId,
        host = NowActiveBarHostState(
            thinkingConversationId = frame.activity.thinkingConversationId,
            isStreamingReplySelected = frame.activity.isStreamingReplySelected,
        ),
        actions = NowActiveBarHostActions(
            onOpenConversation = { context.router.openConversation(ConversationId(it)) },
        ),
    )
/** Keep every owner tab visible even while its catalog row is absent. */
@Composable
internal fun rememberOpenTabs(tabs: ConversationTabsState, conversations: List<DesktopConversationSummary>,
    workspace: ShellWorkspaceState? = null): List<LettaTab> {
    val byId = remember(conversations) { conversations.associateBy { it.id } }
    val unavailable = workspace?.selectedConversationId.takeIf { workspace?.conversationAvailability == FocusAvailability.Unavailable }
    return remember(tabs, byId, unavailable) {
        tabs.openConversationIds.map { id ->
            val row = byId[id]
            LettaTab(id, if (id == unavailable?.value) "Unavailable conversation" else row?.displayTitle() ?: "Conversation",
                row?.agentName, id == tabs.transientConversationId)
        }
    }
}

/** The collapsed sidebar's overflow menu in the header. */
private fun desktopSidebarOverflow(context: DesktopShellContext, frame: DesktopShellFrame): ShellSidebarOverflow {
    val navigator = context.navigator
    return ShellSidebarOverflow(
        mode = navigator.workPlayMode,
        onNewChat = { context.openNewChatForFocusedAgent(frame.focus) },
        onDestination = { navigator.navigate(lensNavTarget(navigator.workPlayMode, it).first) },
        onSettings = { navigator.navigate(DesktopDestination.Settings) },
    )
}

/** The window title, and deep links into the app. */
@Composable
private fun DesktopShellRoutingEffects(
    context: DesktopShellContext,
    frame: DesktopShellFrame,
    onActiveTitleChange: (String) -> Unit,
) {
    val navigator = context.navigator
    val chatState = frame.chatState
    val activeTitle = desktopActiveTitle(navigator.selectedDestination,
        chatState.conversations.firstOrNull { it.id == navigator.selectedConversationId?.value }?.title)
    LaunchedEffect(activeTitle) { onActiveTitleChange(activeTitle) }
    DesktopDeepLinkRouting(
        deepLinks = context.shell.deepLinks,
        actions = DesktopDeepLinkRoutingActions(
            onDestinationSelected = navigator::navigate,
            onPairLink = { navigator.pendingPairLink = it },
        ),
    )
    DesktopFocusProjection(context, chatState)
}

private data class DesktopDeepLinkRoutingActions(
    val onDestinationSelected: (ShellDestination) -> Unit,
    val onPairLink: (String) -> Unit,
)

@Composable
private fun DesktopDeepLinkRouting(deepLinks: MutableStateFlow<DesktopDeepLinkRequest?>, actions: DesktopDeepLinkRoutingActions) {
    DesktopDeepLinkEffect(deepLinks, DesktopDeepLinkHandlers(actions.onDestinationSelected, {}, {}, actions.onPairLink))
}

/** Re-evaluate the owner target when the catalog or its source changes. */
@Composable
private fun DesktopFocusProjection(context: DesktopShellContext, chatState: DesktopChatSurfaceState) {
    val workspace = context.navigator
    LaunchedEffect(workspace.currentFocus, workspace.sourceKey, workspace.sourceGeneration, workspace.focusRevision,
        chatState.conversations, chatState.connectionState, chatState.isLoading) {
        if (workspace.page is ShellDestination.Chat && workspace.currentFocus.conversationId == null) {
            val token = workspace.requestToken()
            context.core.chatController.clearSelection { workspace.accepts(token) }
        }
        projectDesktopFocus(workspace, chatState) { id ->
            val token = workspace.requestToken()
            context.core.chatController.selectConversation(id.value, allowUnlisted = true) { workspace.accepts(token) }
        }
    }
}

/** The window's catalog rows as the owner's references, projected onto its current target ([projectFocus]). */
internal fun projectDesktopFocus(
    workspace: ShellWorkspaceState,
    chatState: DesktopChatSurfaceState,
    select: (ConversationId) -> Unit,
) {
    val references = chatState.conversations.map { row ->
        ShellConversationRef(ConversationId(row.id), row.agentId?.let(::AgentId), row.updatedAtLabel, tags = row.tags)
    }
    workspace.projectFocus(references, select)
}

private fun desktopActiveTitle(destination: DesktopDestination, conversationTitle: String?): String {
    if (destination != DesktopDestination.Conversations) return destination.label
    return conversationTitle ?: DESKTOP_APP_NAME
}
