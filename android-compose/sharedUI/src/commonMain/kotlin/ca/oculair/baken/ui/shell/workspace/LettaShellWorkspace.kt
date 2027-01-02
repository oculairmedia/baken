package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.ui.theme.probeDraw
import ca.oculair.baken.ui.shell.rail.rememberPinnedRailState
import ca.oculair.baken.ui.components.ProvideObjectVerbs
import ca.oculair.baken.ui.host.LocalHostTitlesPage
import ca.oculair.baken.data.objectverbs.VerbOutcome
import ca.oculair.baken.ui.host.Overlay
import ca.oculair.baken.ui.host.OverlayAction
import ca.oculair.baken.ui.host.OverlayResponse
import ca.oculair.baken.ui.host.LocalOverlayHost

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.DrawerState
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.ui.chat.AgentIdentityPill
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import ca.oculair.baken.data.secrets.client.secretRequests
import ca.oculair.baken.ui.secrets.LocalGiveAgents
import ca.oculair.baken.ui.secrets.LocalGiveChannel
import ca.oculair.baken.ui.secrets.LocalSecretRequestHost
import ca.oculair.baken.ui.secrets.SecretRequestHost
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.desktopshell.ShellLayoutReducer
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry
import ca.oculair.baken.ui.canvas.plugin.LocalCanvasDocumentViewerRegistry
import ca.oculair.baken.ui.canvas.plugin.ProvideCanvasDocumentViewerRegistry
import ca.oculair.baken.ui.host.InspectorHost
import ca.oculair.baken.ui.host.LocalOverlaySnackbarSlotCovered
import ca.oculair.baken.ui.host.LocalPaneWindowClass
import ca.oculair.baken.ui.host.OverlayHostRoot
import ca.oculair.baken.ui.host.PaneWindowClass
import ca.oculair.baken.ui.host.ProvideLettaIdiom
import ca.oculair.baken.ui.host.ProvideInspectorHost
import ca.oculair.baken.ui.host.rememberInspectorHost
import ca.oculair.baken.ui.host.rememberOverlayHost
import ca.oculair.baken.ui.mascot.DriveMascotStage
import ca.oculair.baken.ui.mascot.MascotTransportLayer
import ca.oculair.baken.ui.shell.LocalShellFloatingChromeInset
import ca.oculair.baken.ui.shell.execution.ProvideShellExecution
import ca.oculair.baken.ui.shell.sideview.MembersWayIn
import ca.oculair.baken.ui.shell.sideview.ProvideShellReplication
import ca.oculair.baken.ui.shell.ShellNavDrawerSheet
import ca.oculair.baken.ui.shell.rail.LocalRailLane
import ca.oculair.baken.ui.shell.rail.ShellLibraryRail
import ca.oculair.baken.ui.shell.rail.railLightDismiss
import ca.oculair.baken.ui.shell.pages.home.LocalHomeLane
import ca.oculair.baken.ui.shell.sidebar.LocalPanelLane
import ca.oculair.baken.ui.shell.sidebar.LocalSharedNotesToggle
import ca.oculair.baken.ui.settings.LocalShellLayoutReset
import ca.oculair.baken.ui.memory.ReleaseCachesUnderPressure
import ca.oculair.baken.ui.a11y.AccessibilityTraversal
import ca.oculair.baken.ui.a11y.accessibilityTraversal
import ca.oculair.baken.ui.shell.shortcuts.ProvideShortcutHub
import ca.oculair.baken.ui.shell.mouseNavigationButtons
import ca.oculair.baken.ui.shell.shortcuts.rememberShellShortcuts
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanel
import ca.oculair.baken.ui.pairing.journey.JoinRequestOverlay
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.components.LocalConversationLanes
import ca.oculair.baken.ui.components.LocalConversationPurposes
import ca.oculair.baken.ui.mailbox.ProvideAdminRpcMailboxModule
import ca.oculair.baken.ui.mailbox.MailboxModuleActions
import ca.oculair.baken.data.mailbox.client.AdminRpcMailboxClient
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker

/**
 * Shared shell workspace mounted by the desktop window, the browser and the Android activity.
 * The header (tab strip and "+", search, now-active identity), the agent
 * rail, the agent panel (mascot hero, model card, sections, chats, canvases), the page, and the
 * overlays over them, in one overlay root with one inspector frame and one mascot layer.
 *
 * At or above [LettaDimens.Pane.wideBreakpoint] the rail and panel sit beside the page (the panel
 * folds away under the layout's width rule or when collapsed); below it, or with
 * [ShellWorkspaceLayout.forceCompact], they fold into a modal drawer and the header turns minimal
 * ([ShellMinimalHeader]: the agent pill, the search, and the menu that opens the drawer).
 * Hosts only bind: their state into [LettaShellWorkspaceState], their verbs and content into
 * [LettaShellWorkspaceHost].
 */
@Composable
fun LettaShellWorkspace(
    state: LettaShellWorkspaceState,
    host: LettaShellWorkspaceHost,
    modifier: Modifier = Modifier,
    secretChannel: ca.oculair.baken.data.transport.api.IChannelTransport? = null,
    mailboxRpc: AdminRpcInvoker? = null,
    authorizedMailboxContexts: Set<String> = emptySet(),
    mailboxActions: MailboxModuleActions = MailboxModuleActions(),
) {
    ReleaseCachesUnderPressure()
    val secrets = remember(secretChannel) { secretChannel?.let { SecretRequestHost(it.secretRequests()) } }
    val mailboxClient = remember(mailboxRpc) { mailboxRpc?.let(::AdminRpcMailboxClient) }
    ProvideShortcutHub {
        ProvideWorkspaceMailboxModule(state, mailboxClient, authorizedMailboxContexts, mailboxActions) {
            WorkspaceSurface(state, host, modifier, SecretEntry(secrets, secretChannel))
        }
    }
}

/** What the shell's secret request card, secure form and "give a key" action read, all from one channel. */
private class SecretEntry(
    /** Lists and answers requests; null when this host has no secret request client. */
    val host: SecretRequestHost?,
    /** The session the owner's "give a key" action sends over. */
    val channel: ca.oculair.baken.data.transport.api.IChannelTransport?,
)

@Composable
private fun WorkspaceSurface(
    state: LettaShellWorkspaceState,
    host: LettaShellWorkspaceHost,
    modifier: Modifier,
    secrets: SecretEntry,
) {
    val placementTabs = rememberPlacementTabs(state.layout.lanesStore)
    val ownViewers = remember { CanvasDocumentViewerRegistry() }
    val viewers = LocalCanvasDocumentViewerRegistry.current ?: ownViewers
        Surface(modifier = modifier.probeDraw("root").fillMaxSize().testTag(LettaShellWorkspaceTags.WORKSPACE),
            color = MaterialTheme.colorScheme.background,
        ) {
            // The window's one overlay queue (snackbars, undo, banners), drawn over the whole shell.
            WorkspaceOverlayRoot {
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(rememberShellShortcuts(host.events.shortcuts))
                        // A mouse's side buttons step through the workspace's history, anywhere in it.
                        .mouseNavigationButtons(onBack = host.actions.onBack, onForward = host.actions.onForward)
                        .railLightDismiss(state.navigation.rail.expanded, host.actions.onRailDismiss),
                ) {
                    ShellLayoutChangeNotices(state.navigation.rail.agents)
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val width = maxWidth
                        LaunchedEffect(width) { host.events.onWidthChanged(width.value) }
                        val fit = workspaceFit(state.layout, width)
                        ProvideWorkspaceIdiom(fit) {
                            val purposes = rememberConversationPurposes(state.navigation.panel.conversations)
                            CompositionLocalProvider(
                                LocalSearchWindow provides state.header.search?.window,
                                LocalConversationLanes provides host.conversationLanes,
                                LocalConversationPurposes provides purposes,
                                LocalHomeLane provides state.layout.lanes.homeLane().map { it.view },
                                LocalRailLane provides remember(state.layout.lanes) { state.layout.lanes.railLane().map { it.view } },
                                LocalPanelLane provides remember(state.layout.lanes) { state.layout.lanes.panelLane().map { it.view } },
                                LocalShellLayoutReset provides rememberShellLayoutReset(),
                                LocalShellSharedNotes provides rememberSharedNoteBrowser(),
                                LocalBrowserLayout provides state.layout.lanesStore,
                                LocalPlacementTabs provides placementTabs.takeUnless { fit.compact },
                                LocalSharedNotesToggle provides
                                    rememberSharedNotesToggle(LocalShellSharedNotes.current, state.layout.lanesStore, fit.compact),
                                LocalSecretRequestHost provides secrets.host,
                                LocalGiveChannel provides secrets.channel,
                                LocalGiveAgents provides state.navigation.rail.agents,
                            ) {
                                ProvideCanvasDocumentViewerRegistry(viewers) {
                                    ProvideOpenAgentViews(state, fit) {
                                        ProvideObjectVerbs(host.objectPins, shellObjectVerbFeedback()) {
                                            val rail = rememberPinnedRailState(state.navigation.rail, host.objectPins)
                                            val pinnedState = state.copy(navigation = state.navigation.copy(rail = rail))
                                            ProvideShowOnCanvas(host.actions.panel) {
                                                WorkspaceColumn(WorkspaceFrame(pinnedState, host, host.drawer, fit))
                                            }
                                            host.slots.overlays()
                                            // Journey 1: another device wants to join, shown unprompted on every client.
                                            JoinRequestOverlay(LocalShellPairing.current)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
}

/**
 * What the open agent's object views read: its execution picker and where it runs with whether this device's copy is
 * current (replication-v1), each with its way into its view in the workspace's layout.
 */
@Composable
private fun ProvideOpenAgentViews(state: LettaShellWorkspaceState, fit: WorkspaceFit, content: @Composable () -> Unit) {
    val openAgent = state.navigation.panel.agent.agentId?.let(::AgentId)
    val store = state.layout.lanesStore
    ProvideShellExecution(openAgent, store, fit.compact) {
        ProvideShellReplication(openAgent, MembersWayIn(store, fit.compact, LocalShellMembers.current != null), content)
    }
}

@Composable
private fun ProvideWorkspaceMailboxModule(
    state: LettaShellWorkspaceState,
    client: AdminRpcMailboxClient?,
    authorizedContexts: Set<String>,
    actions: MailboxModuleActions,
    content: @Composable () -> Unit,
) {
    // Scope mailbox RPCs to the focused agent; changing focus clears the old aggregate.
    ProvideAdminRpcMailboxModule(
        agentId = state.navigation.panel.agent.agentId?.let(::AgentId),
        client = client,
        authorizedContexts = authorizedContexts,
        actions = actions,
        content = content,
    )
}

@Composable
private fun WorkspaceOverlayRoot(content: @Composable () -> Unit) {
    if (LocalOverlayHost.current == null) {
        OverlayHostRoot(rememberOverlayHost(), Modifier.fillMaxSize(), content)
    } else {
        content()
    }
}

/**
 * How the workspace fits the window: folded into the drawer, whether the window is wide enough for
 * the agent panel at all ([panelFits], the layout's width rule), and whether the panel shows.
 */
private class WorkspaceFit(val compact: Boolean, val panelFits: Boolean, val sidebarVisible: Boolean)

private fun workspaceFit(layout: ShellWorkspaceLayout, width: Dp): WorkspaceFit {
    val panelFits = !ShellLayoutReducer.defaultCollapsedForWidth(width.value)
    return WorkspaceFit(
        compact = layout.forceCompact || width < LettaDimens.Pane.wideBreakpoint,
        panelFits = panelFits,
        // The person's choice, removed (not shrunk) below the layout's width rule.
        sidebarVisible = layout.sidebarVisible && panelFits,
    )
}

// letta-mobile-ckmub.17.36: the workspace is where the root's pointer becomes the idiom.
/**
 * Everything the workspace draws reads the idiom its fit implies
 * ([lettaIdiom]: a compact window is Touch on every platform), and panes resolve against the same
 * fold, so a modal in a narrow desktop window is the phone's sheet.
 */
@Composable
private fun ProvideWorkspaceIdiom(fit: WorkspaceFit, content: @Composable () -> Unit) {
    val windowClass = if (fit.compact) PaneWindowClass.Compact else PaneWindowClass.Wide
    CompositionLocalProvider(LocalPaneWindowClass provides windowClass) {
        ProvideLettaIdiom(compact = fit.compact, content = content)
    }
}

/** One composition's view of the workspace: what it draws and how it fits. */
private class WorkspaceFrame(
    val state: LettaShellWorkspaceState,
    val host: LettaShellWorkspaceHost,
    val drawer: ShellWorkspaceDrawer,
    val fit: WorkspaceFit,
)

/**
 * Where the agent pane's mascot stands: the open drawer when compact, the visible agent sidebar
 * when wide.
 */
private fun WorkspaceFrame.agentPaneVisible(): Boolean =
    if (fit.compact) drawer.open else fit.sidebarVisible && !onAppWidePage()

/** Whether the current page uses the agent sidebar space. */
private fun WorkspaceFrame.onAppWidePage(): Boolean = state.navigation.page?.isAppWidePage == true

/**
 * A compact window's header is the minimal one (every host, the desktop's small window too): the
 * focused agent's pill, the search and the drawer's menu, with no tabs or sidebar control. A wide
 * window too narrow for the agent panel ([WorkspaceFit.panelFits]) keeps its header without the
 * sidebar control, which would have nothing to show or hide there.
 */
@Composable
private fun WorkspaceFrame.header(): ShellWorkspaceHeaderState {
    val navigation = state.navigation
    val base = state.header.copy(
        chatPill = chatHeaderPill(),
        history = ShellHistoryControls(navigation.canGoBack, navigation.canGoForward, host.actions.onBack, host.actions.onForward),
    )
    if (!fit.compact) return base.copy(sidebar = base.sidebar.takeIf { fit.panelFits && !onAppWidePage() })
    val railActions = host.actions.rail
    val currentDrawer = drawer
    // Retain callbacks across frames with the same navigation instead of capturing WorkspaceFrame.
    val verbs = ca.oculair.baken.ui.components.LocalObjectVerbs.current
    val minimal = remember(navigation, railActions, currentDrawer, verbs) {
        val openDrawer = { currentDrawer.open = true }
        ShellMinimalHeader(
            identity = navigation.focusedIdentity(railActions, onSwitch = openDrawer, verbs = verbs),
            onOpenNavigation = openDrawer,
        )
    }
    return base.copy(sidebar = null, tabs = ShellConversationTabs(), minimal = minimal)
}

@Composable
private fun WorkspaceFrame.chatHeaderPill(): (@Composable () -> Unit)? {
    val navigation = state.navigation
    val page = navigation.page as? ShellDestination.Chat ?: return null
    val agent = navigation.panel.agent
    val id = agent.agentId ?: return null
    if (page.agentId != null && page.agentId != id) return null
    val execution = LocalChatExecution.current
    val compact = fit.compact
    val currentDrawer = drawer
    val rail = host.actions.rail
    val verbs = ca.oculair.baken.ui.components.LocalObjectVerbs.current
    return remember(agent, execution, compact, currentDrawer, rail, verbs, navigation.rail.focus) {
        val onSwitch = { if (compact) currentDrawer.open = true else rail.onAgentSelected(id) }
        val identity = navigation.focusedIdentity(rail, onSwitch, verbs)
        identity?.takeIf { it.agentId == id }?.let { shown ->
            @Composable { AgentIdentityPill(shown, execution, Modifier.widthIn(max = LettaDimens.Pane.headerIdentityMaxWidth)) }
        }
    }
}

/**
 * The workspace owns the window's insets once, for every host: the side cutouts here, the
 * status bar under the inline header (its colour runs up behind it), and the page below takes the
 * top as consumed so no page pads for it again (the compact drawer pads its own content for it).
 * A compact inline window has no header bar: the body runs up under the status bar, the minimal
 * header floats over it, and the pages get the band they lie under as
 * [LocalShellFloatingChromeInset] instead. The bottom bar and the keyboard stay
 * the pages' (the composer rides the keyboard). A window without insets (desktop, browser) sees none.
 */
@Composable
private fun WorkspaceColumn(frame: WorkspaceFrame) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
        val header = frame.header()
        val floating = frame.floatingChrome(header)
        when (val chrome = frame.host.chrome) {
            ShellWindowChrome.Inline -> if (floating == null) InlineHeader(header)
            is ShellWindowChrome.Hoisted -> SideEffect { chrome.onHeader(header) }
        }
        // A header that already names the page keeps the page from titling itself again.
        CompositionLocalProvider(LocalHostTitlesPage provides header.namesPage()) {
            WorkspaceBody(frame, floating, Modifier.weight(1f))
        }
    }
}

/** A compact window drawn inline floats its minimal header over the page instead of drawing a bar. */
@Composable
private fun WorkspaceFrame.floatingChrome(header: ShellWorkspaceHeaderState): FloatingChrome? {
    if (!fit.compact || host.chrome != ShellWindowChrome.Inline) return null
    val statusBar = with(LocalDensity.current) { WindowInsets.safeDrawing.getTop(this).toDp() }
    return FloatingChrome(header, statusBar)
}

/**
 * The header at the top of the page; with tabs the active tab runs into the page, so no line. Its
 * height is the bar's, as a title bar bounds it on the desktop: the header's free width fills its
 * height, so an unbounded header would take the whole window and leave the body none.
 */
@Composable
private fun InlineHeader(header: ShellWorkspaceHeaderState) {
    val tabbed = header.tabs.tabs.isNotEmpty()
    ShellWorkspaceHeader(
        header,
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .height(header.barHeight(plain = LettaDimens.Control.minTouchTarget))
            .testTag(LettaShellWorkspaceTags.INLINE_HEADER),
    )
    if (!tabbed) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun WorkspaceBody(frame: WorkspaceFrame, floating: FloatingChrome?, modifier: Modifier) {
    // The panel's card and the page's panels open their detail in the frame around the page.
    val inspectors = rememberInspectorHost()

    DriveMascotStage(frame.state.navigation.rail.focus.selectedAgentId?.let(::AgentId), frame.agentPaneVisible())
    Box(modifier.fillMaxWidth()) {
        // Every seated mascot draws here, over the shell, and travels between seats (wbin4.4).
        MascotTransportLayer {
            ProvideInspectorHost(inspectors) {
                CompositionLocalProvider(LocalShellFloatingChromeInset provides (floating?.inset ?: 0.dp)) {
                    if (frame.fit.compact) CompactBody(frame, inspectors, floating) else WideBody(frame, inspectors)
                }
            }
        }
    }
}

@Composable
private fun WideBody(frame: WorkspaceFrame, inspectors: InspectorHost) {
    val navigation = frame.state.navigation
    // The page, rail and panel sit under the inline header, which padded for the status bar.
    val underHeader = Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
    Row(Modifier.fillMaxSize().then(underHeader).testTag(LettaShellWorkspaceTags.WIDE)) {
        ShellLibraryRail(
            state = navigation.rail,
            actions = frame.host.actions.rail,
            modifier = Modifier.accessibilityTraversal(AccessibilityTraversal.SIDEBAR),
        )
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SidebarPageLayout(
            visible = frame.agentPaneVisible(),
            reducedMotion = frame.state.layout.reducedMotion,
            sidebarModifier = Modifier.accessibilityTraversal(AccessibilityTraversal.SIDEBAR),
            sidebar = {
                ShellAgentPanel(
                    state = navigation.panel,
                    actions = frame.host.actions.panel,
                    modifier = Modifier.width(LettaDimens.Pane.agentPanelWidth).fillMaxHeight()
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                    agentCard = frame.host.slots.agentCard,
                )
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            },
        ) {
            ShellWorkspaceLanes(frame.host, frame.state, inspectors, compact = false)
        }
    }
}

@Composable
private fun CompactBody(frame: WorkspaceFrame, inspectors: InspectorHost, floating: FloatingChrome?) {
    val drawer = frame.drawer
    val slots = frame.host.slots
    val drawerState = remember(drawer) { DrawerState(DrawerValue.Closed) }
    val requested = drawer.open
    LaunchedEffect(drawer, requested) {
        if (requested) drawerState.open() else drawerState.close()
        // Material also confirms programmatic animations, including intermediate anchors.
        // Only observe a subsequent settled gesture/scrim change, never the animation we drove.
        val settled = snapshotFlow { drawerState.isOpen }.first { it != requested }
        if (drawer.open == requested) drawer.open = settled
    }
    // Under the open drawer's scrim nothing in the page can be pressed: a snackbar slot there stands
    // down and the window draws the notice (and its Undo) over the drawer.
    val covered = remember(drawerState) {
        { drawerState.targetValue == DrawerValue.Open || drawerState.currentValue == DrawerValue.Open }
    }
    ModalNavigationDrawer(
        drawerState = drawerState,
        // A running drawer drag grabs DOWN immediately, even over a visible row. Let rows take it.
        gesturesEnabled = !drawerState.isAnimationRunning,
        drawerContent = {
            ShellNavDrawerSheet(
                state = frame.state.navigation.drawerState(),
                actions = frame.host.actions.closing(drawer),
                agentCard = slots.agentCard,
            )
        },
        modifier = Modifier.testTag(LettaShellWorkspaceTags.COMPACT),
    ) {
        // The page under the floating header, inside the drawer's content so the open drawer covers both.
        // The page takes the top inset as consumed (it gets the floating band instead); the drawer is
        // not under that, so its sheet still pads its rail and panel below the status bar.
        CompositionLocalProvider(LocalOverlaySnackbarSlotCovered provides covered) {
            Box(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
                Row(Modifier.fillMaxSize()) {
                    ShellWorkspaceLanes(frame.host, frame.state, inspectors, compact = true)
                }
                floating?.let { ShellFloatingHeader(it) }
            }
        }
    }
}

/**
 * The collapsible sidebar container: removed (not shrunk) when hidden, and with reduced motion the
 * transition is skipped rather than shortened.
 */
@Composable
internal fun ShellCollapsibleSidebar(
    visible: Boolean,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    motion: MutableTransitionState<Boolean> = rememberSidebarMotion(visible, reducedMotion),
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visibleState = motion,
        enter = if (reducedMotion) EnterTransition.None else expandHorizontally(),
        exit = if (reducedMotion) ExitTransition.None else shrinkHorizontally(),
        modifier = modifier,
    ) {
        Row(Modifier.fillMaxHeight()) { content() }
    }
}


@Composable
private fun shellObjectVerbFeedback(): (VerbOutcome, (() -> Unit)?) -> Unit {
    val overlays = LocalOverlayHost.current
    return remember(overlays) { { outcome, retry ->
        val reason = when (outcome) {
            is VerbOutcome.Failed -> outcome.reason
            is VerbOutcome.Unavailable -> outcome.reason
            is VerbOutcome.InvalidInput -> outcome.errors.values.joinToString()
            is VerbOutcome.Updated, is VerbOutcome.Open, VerbOutcome.Cancelled -> null
        }
        if (reason != null) overlays?.show(Overlay.Snackbar(reason, response = OverlayResponse(
            action = retry?.let { OverlayAction("Retry", it) },
        )))
    } }
}
