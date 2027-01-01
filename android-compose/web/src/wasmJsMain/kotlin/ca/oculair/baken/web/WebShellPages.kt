package ca.oculair.baken.web

import ca.oculair.baken.data.search.hostSearch
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.ui.chat.session.TimelineSubagentViewSessions
import ca.oculair.baken.ui.chat.subagents.rememberSubagentDualView
import ca.oculair.baken.ui.chat.subagents.rememberSubagentDualViewHost
import ca.oculair.baken.ui.shell.workspace.ShellChatLook
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.remember
import ca.oculair.baken.data.desktopshell.ShellLayoutEvent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.plugin.catalog.UnavailablePluginCatalog
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.shell.workspace.OpenConversation
import ca.oculair.baken.ui.shell.workspace.OpenConversationAgentContextCard
import ca.oculair.baken.ui.shell.workspace.OpenConversationContextSession
import ca.oculair.baken.ui.context.AgentContextCardBinding
import ca.oculair.baken.ui.shell.workspace.rememberOpenConversationChat
import ca.oculair.baken.ui.chat.surface.rememberChatDockGeometry
import ca.oculair.baken.ui.settings.BackendConnectionNoticeActions
import ca.oculair.baken.ui.settings.BackendConnectionStatusRow
import ca.oculair.baken.ui.settings.SettingsPageState
import ca.oculair.baken.ui.settings.defaultUnifiedSearchOptions
import ca.oculair.baken.ui.shell.ShellPage
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources
import ca.oculair.baken.ui.shell.workspace.openSearchHit
import ca.oculair.baken.ui.shell.pages.ShellAgentEditorHost
import ca.oculair.baken.ui.shell.pages.home.HomePageOptions
import ca.oculair.baken.ui.shell.pages.ShellHomeHost
import ca.oculair.baken.ui.shell.pages.ShellHostPages
import ca.oculair.baken.ui.shell.pages.ShellPageFocus
import ca.oculair.baken.ui.shell.pages.ShellPageHost
import ca.oculair.baken.ui.shell.pages.plugins.PluginsPageBinding
import ca.oculair.baken.ui.shell.pages.plugins.shellPluginsPage
import ca.oculair.baken.ui.shell.pages.rememberShellPageDeps
import ca.oculair.baken.ui.shell.shellSettingsPage
import ca.oculair.baken.ui.shell.workspace.workspaceNavigation
import ca.oculair.baken.ui.shell.workspace.workspaceNavigationActions
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceSlots
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspaceState
import ca.oculair.baken.ui.shell.workspace.ShellCanvasOwner
import ca.oculair.baken.ui.shell.workspace.ShellChatDestination
import ca.oculair.baken.ui.shell.workspace.ShellChatPage
import ca.oculair.baken.ui.shell.workspace.ShellChatWaiting
import ca.oculair.baken.ui.shell.workspace.ShellChatWaitingPage
import ca.oculair.baken.ui.shell.workspace.ShellWindowChrome
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceEvents
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceLayout
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceOverlayActions
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceOverlayData
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceOverlays
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceSearch
import ca.oculair.baken.ui.shell.workspace.rememberShellChatPresentation
import ca.oculair.baken.data.chat.runtime.toChatConversationSummaries
import ca.oculair.baken.web.chat.WebChatSessionPort
import kotlin.time.Instant

/**
 * letta-mobile-ckmub.17.4: the browser binds the same [ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace]
 * the desktop window does: the shared navigation over the workspace and its roster, the shared pages
 * in the main pane, the shared overlays, and the shared agent context card with the connection's status.
 */
internal fun WebShell.workspaceState(
    page: WebPageInputs,
    header: ShellWorkspaceHeaderState,
    now: Instant,
    layout: ShellWorkspaceLayout,
) =
    LettaShellWorkspaceState(header, workspace.workspaceNavigation(backend.roster, now, conversations = page.chat.list), layout)

/** The web's part in the workspace, kept across passes: every slot reads the [page] as it now stands. */
internal fun webWorkspaceHost(shell: WebShell, page: androidx.compose.runtime.State<WebPageInputs>): LettaShellWorkspaceHost {
    val workspace = shell.workspace
    return LettaShellWorkspaceHost(
        conversationLanes = page.value.session.graph.conversationLanes,
        objectPins = page.value.session.controllers.home.objectPins,
        actions = shell.navigator.workspaceNavigationActions(page.value.chat.list),
        slots = LettaShellWorkspaceSlots(
            main = { modifier ->
                val deps = rememberShellPageDeps(page.value.session.graph, page.value.session.controllers, webPageHost(shell, page.value))
                ShellPage(destination = workspace.destination, deps = deps, modifier = modifier)
            },
            agentCard = {
                Column {
                    val session = webContextSession(shell, page.value)
                    OpenConversationAgentContextCard(session, workspace.focusedAgentId, page.value.openConversation()) { picker ->
                        AgentContextCardBinding(session.context.cardDeps(attention = null), picker)
                    }
                    BackendConnectionStatusRow(page.value.connection)
                }
            },
            // The browser has no background-task roster yet (parity-exemptions.txt).
            sidePane = {},
            overlays = {
                ShellWorkspaceOverlays(workspace.overlays, webOverlayData(shell, page.value), webOverlayActions(shell))
            },
        ),
        chrome = ShellWindowChrome.Inline,
        drawer = shell.drawer,
        events = ShellWorkspaceEvents(
            onWidthChanged = { shell.layout.dispatch(ShellLayoutEvent.WindowWidthChanged(it)) },
            shortcuts = webShortcuts(shell),
        ),
    )
}

/** The header search and the palette look through the roster, the conversations and the Settings rows. */
internal fun webSearch(shell: WebShell, page: WebPageInputs) =
    ShellWorkspaceSearch(home = page.session.controllers.home, sources = webSearchSources(shell, page))

private fun webSearchSources(shell: WebShell, page: WebPageInputs) = UnifiedSearchSources(
    messageSearch = page.session.graph.channelTransport.hostSearch(),
    conversations = page.chat.list.state.conversations.toChatConversationSummaries(shell.backend.roster.toMap()),
    agents = shell.backend.agents.value,
    agentId = shell.workspace.focusedAgentId?.value,
    settings = defaultUnifiedSearchOptions(shell.backend.config.value),
    prepareConversations = page.chat.owner?.lists?.let { it::prepareSearch },
    conversationPreparationError = page.chat.list.state.searchError,
)

private fun webOverlayData(shell: WebShell, page: WebPageInputs) = ShellWorkspaceOverlayData(
    searchSources = webSearchSources(shell, page),
    railAgents = shell.backend.roster,
    rosterAgents = shell.backend.agents.value,
)

private fun webOverlayActions(shell: WebShell) = ShellWorkspaceOverlayActions(
    onOpenAgent = { shell.navigator.openAgent(AgentId(it)) },
    onNewAgent = shell.workspace::openNewAgent,
    onOpenSearchHit = { shell.navigator.openSearchHit(it) },
)

private fun webPageHost(shell: WebShell, page: WebPageInputs): ShellPageHost {
    val workspace = shell.workspace
    val focused = workspace.focusedAgentId
    val services = page.session.services
    return ShellPageHost(
        navigator = shell.navigator,
        focus = ShellPageFocus(focused, shell.backend.agents.value.firstOrNull { it.id == focused }?.name),
        pages = ShellHostPages(
            chat = page.chat.port?.let { port -> webChatPage(shell, page, port) },
            connected = page.connection is BackendConnectionStatus.Connected,
            settings = shellSettingsPage(
                SettingsPageState(shell.backend.config.value, page.connection),
                page.settings,
                onBack = { workspace.navigate(ShellDestination.Chat()) },
            ),
            // The host's plugin views need the desktop's canvas relay; a browser lists none yet.
            plugins = shellPluginsPage(PluginsPageBinding(UnavailablePluginCatalog())),
            fallback = webWaitingPage(shell, page),
        ),
        home = ShellHomeHost(options = HomePageOptions(showSearch = false)),
        agentEditor = ShellAgentEditorHost(onRosterChanged = page.session.onRosterChanged),
        modelControl = services.gateway.modelControl,
        settings = services.settings,
    )
}

/**
 * letta-mobile-o4ygk.4.5: the conversation is the shared [ShellChatDestination] in the Pointer idiom,
 * on its board in the browser's store. The mascot beside the composer brings the agents back.
 */
private fun webChatPage(shell: WebShell, page: WebPageInputs, port: WebChatSessionPort) =
    ShellPageContent<ShellDestination> { _, modifier ->
    val target = port.target
    val agentNames = shell.backend.roster.toMap()
    // letta-mobile-zxk2n.8: subagents open in the dual view; the web has no registry, so a row opens its child's default conversation.
    val subagentViews = rememberSubagentDualView(ConversationId(target.conversationId), webSubagentViewSessions(page))
    val modelPicker = rememberOpenConversationChat(webContextSession(shell, page), port.openConversation(), port::updateContextUsage)
    val base = remember(agentNames, shell, modelPicker) {
        ChatSurfaceHost(resolveAgentName = agentNames::get, openAgentPane = shell::showNavigation, modelPicker = modelPicker)
    }
    val host = rememberSubagentDualViewHost(base, subagentViews, emptyList())
    ShellChatDestination(
        page = ShellChatPage(
            port = port,
            host = host,
            board = page.canvas.board,
            owner = ShellCanvasOwner(target.conversationId, target.agentId, target.agentName),
            dockGeometry = rememberChatDockGeometry(page.canvas.dockGeometry),
        ),
        presentation = rememberShellChatPresentation(page.canvas.openOnCanvas, session = port),
        modifier = modifier,
        look = ShellChatLook(subagentViews = subagentViews),
    )
}

/** A conversation that has not opened: the connection and the way on. */
private fun webWaitingPage(shell: WebShell, page: WebPageInputs) = ShellPageContent<ShellDestination> { _, modifier ->
    ShellChatWaitingPage(
        waiting = ShellChatWaiting(
            connection = page.connection,
            opening = shell.workspace.page is ShellDestination.Chat && page.connectedAndOpening(),
            error = page.chat.list.state.error,
        ),
        actions = BackendConnectionNoticeActions(
            onOpenSettings = { shell.workspace.navigate(ShellDestination.Settings()) },
            onShowAgents = shell::showNavigation,
            onRetry = shell.backend::retry.takeIf { page.connection is BackendConnectionStatus.Failed },
        ),
        modifier = modifier,
    )
}

/** What the shared context meter, card and model picker read: the live graph, the gateway's routes and the roster. */
internal fun webContextSession(shell: WebShell, page: WebPageInputs) = OpenConversationContextSession(
    graph = page.session.graph,
    routes = page.session.services.gateway.contextRoutes,
    modelControl = page.session.services.gateway.modelControl,
    agents = shell.backend.agents.value,
    onAddProvider = { shell.workspace.navigate(ShellDestination.Providers) },
)

private fun WebChatSessionPort.openConversation() = OpenConversation(target.agentId, target.conversationId, this, models)

private fun WebPageInputs.openConversation(): OpenConversation? = chat.port?.openConversation()

private fun webSubagentViewSessions(page: WebPageInputs) = TimelineSubagentViewSessions(page.session.services.gateway::subagentTimeline)

private fun WebPageInputs.connectedAndOpening() = connection is BackendConnectionStatus.Connected && chat.list.state.opening

internal fun WebPageInputs.compactionFocus(
    ui: ca.oculair.baken.ui.chat.render.ChatUiState?, stop: ca.oculair.baken.data.chat.stop.ChatStop?) =
    ca.oculair.baken.ui.context.ContextConversationFocus(chat.port?.target?.agentId, chat.port?.target?.conversationId,
        ca.oculair.baken.ui.context.replyActive(ui?.isStreaming == true || ui?.isAgentTyping == true, stop, ui?.runPhase?.isBusy == true))
