package ca.oculair.baken.desktop

import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.chat.runtime.ConversationSummary
import ca.oculair.baken.data.chat.runtime.ConversationSummaryUpdate
import ca.oculair.baken.data.chat.runtime.displayTitle
import ca.oculair.baken.desktop.commands.DesktopSlashCommandBinding
import ca.oculair.baken.data.context.ContextWindowUsageState
import ca.oculair.baken.data.lens.WorkPlayLens
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.subagents.visibleRunningCount
import ca.oculair.baken.desktop.agent.agentEditorHost
import ca.oculair.baken.ui.pairing.InstallAndPairBindings
import ca.oculair.baken.ui.pairing.composition.installAndPairBindings
import ca.oculair.baken.ui.shell.workspace.ShellCanvasOwner
import ca.oculair.baken.ui.chat.session.ChatHostCommand
import ca.oculair.baken.ui.chat.session.ChatComposerHostInputs
import ca.oculair.baken.data.chat.conversations.ClientCommandRoutes
import ca.oculair.baken.desktop.chat.DesktopChatSubagents
import ca.oculair.baken.desktop.chat.DesktopChatSessionPort
import ca.oculair.baken.desktop.chat.DesktopSharedChatPage
import ca.oculair.baken.desktop.chat.DesktopSharedChatPageNavigation
import ca.oculair.baken.desktop.chat.DesktopSharedChatPageState
import ca.oculair.baken.ui.chat.subagents.BackgroundTasksToggle
import ca.oculair.baken.ui.context.rememberFocusedContextUsage
import ca.oculair.baken.ui.chat.subagents.SubagentTodoLoader
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.pages.ShellHostPages
import ca.oculair.baken.ui.shell.pages.ShellPageFocus
import ca.oculair.baken.ui.shell.pages.ShellPageHost
import ca.oculair.baken.ui.shell.pages.rememberShellPageDeps
import ca.oculair.baken.ui.shell.pages.providersEntry
import ca.oculair.baken.ui.shell.pages.RenameChatOverlay

/** What the shared chat page takes from the shell: the composer's commands and context reading, and the canvas. */
private data class DesktopShellChatHost(
    val composerCommands: List<ChatHostCommand>,
    val contextUsage: ContextWindowUsageState,
    val openConversationCanvas: () -> Unit,
    val agentNamesById: Map<String, String>,
)

/** The shared KMP chat page's own inputs: its session port, and the shell host. */
private data class DesktopShellSharedPage(
    val port: DesktopChatSessionPort,
    val host: DesktopShellChatHost,
)

/** The conversation (or the chosen destination), with the agent editor or a canvas beside it. */
@Composable
internal fun RowScope.DesktopShellMainPane(context: DesktopShellContext, frame: DesktopShellFrame) {
    val host = rememberDesktopShellChatHost(context, frame)
    DesktopMainContentPane(
        inputs = desktopMainContentInputs(context, frame, host),
        actions = desktopMainContentActions(context),
        modifier = Modifier.weight(1f).fillMaxHeight(),
    )
    val conversation = frame.chatState.conversations.firstOrNull { it.id == frame.chatState.selectedConversationId }
    RenameChatOverlay(context.overlays.renameChat, conversation?.displayTitle(), { context.overlays.renameChat = false }) { title ->
        conversation?.let { context.core.chatController.conversationManagement.rename(
            ConversationSummaryUpdate(ConversationId(it.id), ConversationSummary(title)),
        ) }
    }
}

@Composable
private fun rememberDesktopShellChatHost(context: DesktopShellContext, frame: DesktopShellFrame): DesktopShellChatHost {
    val core = context.core
    val navigator = context.navigator
    val focus = frame.focus
    val selectedConversationId = frame.chatState.selectedConversationId
    val agentSlashCommands by context.panels.agentSlashCommands
    val showDockedCanvas = context.showDockedCanvasAction()
    val composerCommands = rememberDesktopComposerCommands(
        DesktopComposerCommandsParams(
            chatController = core.chatController,
            agentSlashCommands = agentSlashCommands,
            selectedConversationId = selectedConversationId,
            selectedAgentId = focus.selectedAgentId,
            selectedAgentName = focus.selectedAgentName,
            selectedDestination = navigator.selectedDestination,
            canvasStore = core.canvasShell.store,
            chatScope = core.chatScope,
            onNavigate = { navigator.selectedDestination = it },
            onCreateAgent = navigator::openNewAgent,
            onEditAgent = { navigator.editAgentId = it?.let(::AgentId) },
            onCanvasSessionChange = { core.canvasShell.activeSession = it },
            showDockedCanvas = showDockedCanvas,
            client = ClientCommandRoutes(
                search = { context.overlays.commandPalette = true },
                models = context.modelPicker::open,
                rename = { context.overlays.renameChat = true },
                newChat = { context.openNewChatForFocusedAgent(focus) },
            ),
        ),
    )
    val rosterAgents = focus.rosterAgents
    val contextUsage = rememberShellContextUsage(context, frame)
    return DesktopShellChatHost(
        composerCommands = composerCommands,
        contextUsage = contextUsage,
        openConversationCanvas = showDockedCanvas,
        agentNamesById = remember(rosterAgents) { rosterAgents.associate { it.id.value to it.name } },
    )
}

/** letta-mobile-r2zo8: the composer chip's reading for the focused conversation. */
@Composable
private fun rememberShellContextUsage(context: DesktopShellContext, frame: DesktopShellFrame): ContextWindowUsageState =
    rememberFocusedContextUsage(
        focus = frame.contextFocus(),
        readings = context.core.sessionGraph.value.contextTokenReadings,
        breakdown = context.core.sessionGraph.value.contextBreakdown,
        window = rememberDesktopContextWindow(context, frame),
    )

private fun DesktopShellFrame.conversationCanvasOwner(): ShellCanvasOwner {
    return ShellCanvasOwner(chatState.selectedConversationId, focus.selectedAgentId, focus.selectedAgentName)
}

@Composable
private fun desktopMainContentInputs(
    context: DesktopShellContext,
    frame: DesktopShellFrame,
    host: DesktopShellChatHost,
): DesktopMainContentInputs {
    val core = context.core
    val navigator = context.navigator
    return DesktopMainContentInputs(
        agentEditor = navigator.agentEditor,
        selectedDestination = navigator.selectedDestination,
        pageDestination = navigator.pageFor(null, null),
        selectedConversationId = frame.chatState.selectedConversationId,
        pages = rememberShellPageDeps(core.sessionGraph.value, context.panels.libraries, desktopPageHost(context, frame, host)),
        activeCanvasSession = core.canvasShell.activeSession,
        dockedCanvasId = context.sharedChat.dockedCanvas.dockedCanvasId,
    )
}

/** letta-mobile-ckmub.17.5: what the desktop adds to the shared shell pages: its chat, Settings, plugins and editor extras. */
@Composable
private fun desktopPageHost(context: DesktopShellContext, frame: DesktopShellFrame, host: DesktopShellChatHost): ShellPageHost {
    val core = context.core
    val chat = desktopSharedChatPage(context, frame, host)
    val focus = frame.focus
    return ShellPageHost(
        navigator = context.router,
        focus = ShellPageFocus(focus.selectedAgentId?.let(::AgentId), focus.selectedAgentName),
        pages = ShellHostPages(
            chat = ShellPageContent { _, modifier -> chat(modifier) },
            connected = frame.chatState.hasBackendConnection(),
            settings = desktopSettingsPage(desktopSettingsInputs(context, frame), desktopSettingsActions(context)),
            plugins = desktopPluginsPage(core.bootstrap.dataBindings.pluginViews, ca.oculair.baken.ui.window.rememberDesktopFileDialogs()),
            slots = DesktopChannelsPageSlots,
        ),
        home = rememberDesktopHomeHost(context, frame),
        agentEditor = context.agentEditorHost(),
        modelControl = core.bootstrap.dataBindings.modelControl,
        settings = core.bootstrap.secureSettingsStore,
    )
}

@Composable
private fun desktopSettingsInputs(context: DesktopShellContext, frame: DesktopShellFrame): DesktopSettingsInputs {
    val core = context.core
    val nucleusState by core.nucleusController.state.collectAsState()
    return DesktopSettingsInputs(
        railRecencyDays = core.railPrefs.recencyDays,
        state = core.bootstrap.bootstrapState,
        nucleus = nucleusState,
        localRuntimeProvider = core.localConfig.providerState,
        localBackendDirectory = core.localConfig.directoryState,
        pairing = desktopPairingBindings(context, frame),
        localRuntime = core.localConfig.runtime,
    )
}

/** Shared by Settings and the shell module over the node this desktop is attached to. */
@Composable
internal fun desktopPairingBindings(context: DesktopShellContext, frame: DesktopShellFrame): InstallAndPairBindings {
    val core = context.core
    val title = ca.oculair.baken.ui.pairing.PairingStrings.INVITE_TITLE
    val share = ca.oculair.baken.ui.share.rememberDesktopInviteShareLauncher(core.chatScope, title)
    return installAndPairBindings(
        ca.oculair.baken.desktop.pairing.DesktopPairingPorts(
            core.confirmedHosts, core.bootstrap.applyConfig, core.bootstrap.bootstrapState.pairingRpc,
        ) { core.bootstrap.dataBindings.sessionGraphProvider.current.channelTransport.hostCapabilities },
        ca.oculair.baken.desktop.pairing.DesktopPairingShell(frame.focus.rosterAgents, context.navigator, share),
    )
}

private fun desktopMainContentActions(context: DesktopShellContext): DesktopMainContentActions {
    val chatController = context.core.chatController
    val canvasShell = context.core.canvasShell
    val navigator = context.navigator
    return DesktopMainContentActions(
        onEditAgentClose = { navigator.editAgentId = null },
        onCloseCanvas = canvasShell::close,
        onShareCanvasToChat = { bytes, mimeType ->
            handleDesktopShareCanvasToChat(bytes, mimeType, chatController) {
                navigator.selectedDestination = DesktopDestination.Conversations
                canvasShell.close()
            }
        },
    )
}

private fun desktopSettingsActions(context: DesktopShellContext): DesktopSettingsActions {
    val core = context.core
    val bootstrap = core.bootstrap
    return DesktopSettingsActions(
        onRailRecencyDaysChange = core.railPrefs::updateRecencyDays,
        onOpenProviders = providersEntry(bootstrap.dataBindings.modelControl) {
            context.navigator.navigate(ShellDestination.Providers)
        },
        onOpenPlugins = { context.navigator.navigate(ShellDestination.Plugins) },
        pluginViews = bootstrap.dataBindings.pluginViews,
        onConfigSaved = { bootstrap.applyConfig(it) },
        onTokenCleared = { bootstrap.applyConfig(bootstrap.activeConfig.copy(accessToken = null)) },
        onIrohIdentityReset = { context.overlays.irohResetConfirm = true },
        nucleus = destinationNucleusActions(core.nucleusController, context.shell.window),
        localRuntimeProvider = core.localConfig.providerActions,
        localBackendDirectory = core.localConfig.directoryActions,
    )
}

/** letta-mobile-ckmub.3.11: the shared KMP chat page, desktop's only chat. */
private fun desktopSharedChatPage(
    context: DesktopShellContext,
    frame: DesktopShellFrame,
    host: DesktopShellChatHost,
): @Composable (Modifier) -> Unit {
    val page = DesktopShellSharedPage(context.sharedChat.port, host)
    return { pageModifier -> DesktopShellSharedChatPage(page, context, frame, pageModifier) }
}

@Composable
private fun DesktopShellSharedChatPage(
    page: DesktopShellSharedPage,
    context: DesktopShellContext,
    frame: DesktopShellFrame,
    modifier: Modifier,
) {
    val canonicalPresentation by context.core.chatController.canonicalPresentation.collectAsState()
    DesktopSharedChatPage(
        state = DesktopSharedChatPageState(
            port = page.port,
            slashCommands = DesktopSlashCommandBinding(
                { context.core.sessionGraph.value },
                { context.core.chatController.state.value.selectedConversation },
                context.core.chatController::isSelectionCurrent,
            ),
            pagedTimeline = canonicalPresentation.takeIf { context.core.chatController.isSelectionCurrent() },
            hostInputs = ChatComposerHostInputs(
                commands = page.host.composerCommands,
                mentionables = frame.lists.mentionables,
                contextUsage = page.host.contextUsage,
                placeholder = WorkPlayLens.composerPlaceholder(context.navigator.workPlayMode, frame.focus.selectedAgentName),
            ),
            errorMessage = frame.chatState.errorMessage,
            canvasStore = context.core.canvasShell.store,
            canvasOwner = frame.conversationCanvasOwner(),
            dockGeometry = context.panels.chatDockGeometry,
            canvasHeaderTrailing = backgroundTasksHeaderToggle(context, frame),
            dockedCanvas = context.sharedChat.dockedCanvas,
            subagents = rememberDesktopChatSubagents(context, frame),
        ),
        navigation = DesktopSharedChatPageNavigation(
            openCanvas = { page.host.openConversationCanvas() },
            openAgent = { context.router.openAgent(AgentId(it)) },
            modelPicker = context.modelPicker,
            // The mascot opens the agent pane; its pencil opens the editor.
            openAgentPane = { context.openAgentPane() },
            editAgent = { context.navigator.editAgentId = frame.focus.selectedAgentId?.let(::AgentId) },
            agentNamesById = page.host.agentNamesById,
            recentInteractions = rememberDesktopRecentInteractions(context, frame),
        ),
        modifier = modifier,
    )
}

/** Binds this page's shared subagent rings to the registry and viewed conversations. */
@Composable
private fun rememberDesktopChatSubagents(context: DesktopShellContext, frame: DesktopShellFrame): DesktopChatSubagents? {
    val repository = context.panels.subagents.repository
    val loader = remember(repository) { repository?.let { repo -> SubagentTodoLoader { target -> repo.todos(target.toolCallId) } } }
    return loader?.let { DesktopChatSubagents(frame.lists.activeSubagents, it, frame.lists.subagentsWithHistory, frame.subagentViews) }
}

/**
 * The background-tasks toggle in the shared page's canvas header: only while the tasks pane is
 * closed and there is a repository to list.
 */
private fun backgroundTasksHeaderToggle(context: DesktopShellContext, frame: DesktopShellFrame): (@Composable () -> Unit)? {
    val navigator = context.navigator
    if (navigator.showBackgroundTasks || context.panels.subagents.repository == null) return null
    val activeSubagents = frame.lists.activeSubagents
    return {
        BackgroundTasksToggle(
            runningCount = activeSubagents.visibleRunningCount(),
            onClick = { navigator.showBackgroundTasks = true },
            inBar = true,
        )
    }
}
