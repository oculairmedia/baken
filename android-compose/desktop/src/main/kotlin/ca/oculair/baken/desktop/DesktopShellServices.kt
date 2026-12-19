package ca.oculair.baken.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.FocusRequester
import ca.oculair.baken.data.commands.AgentSlashCommand
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.desktop.workspace.DesktopWorkspaceSources
import ca.oculair.baken.desktop.workspace.memfs
import ca.oculair.baken.ui.shell.pages.ShellLibraryControllers
import ca.oculair.baken.ui.shell.pages.ShellLibrarySources
import ca.oculair.baken.ui.shell.pages.rememberShellLibraryControllers
import ca.oculair.baken.data.notify.AttentionPrefsRepository
import ca.oculair.baken.data.notify.StoredAttentionPrefs
import ca.oculair.baken.data.runtime.AgentDefaultsRepository
import ca.oculair.baken.data.runtime.forBackend
import ca.oculair.baken.data.runtime.StoredAgentDefaults
import ca.oculair.baken.data.repository.SubagentRepository
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcAgentDirectory
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.desktop.canvas.DesktopCanvasShell
import ca.oculair.baken.desktop.canvas.rememberDesktopCanvasShell
import ca.oculair.baken.desktop.chat.DesktopChatController
import ca.oculair.baken.desktop.chat.DesktopChatSurfaceState
import ca.oculair.baken.desktop.chat.DesktopImageAttachmentLoader
import ca.oculair.baken.desktop.data.DesktopPreferences
import ca.oculair.baken.data.session.graph.SharedSessionRepositoryGraph
import ca.oculair.baken.desktop.phone.LocalDesktopPhone
import ca.oculair.baken.desktop.phone.reducedMotionOr
import ca.oculair.baken.ui.chat.session.ChatDockGeometry
import ca.oculair.baken.ui.chat.surface.rememberChatDockGeometry
import ca.oculair.baken.ui.shell.workspace.ShellLayoutController
import ca.oculair.baken.ui.shell.workspace.rememberShellLayoutController
import kotlinx.coroutines.CoroutineScope

/** The shell's sidebar layout: its controller, the reduced-motion preference, and the toggle's focus. */
internal data class DesktopShellLayout(
    val controller: ShellLayoutController,
    val reducedMotion: Boolean,
    val sidebarToggleFocusRequester: FocusRequester,
)

/** The live node transport (an Iroh node, or the desktop's own node) and its admin-RPC agent directory; both null for a direct App Server. */
internal class DesktopIrohLink<T : IChannelTransport>(val transport: T?) {
    val agentDirectory = transport?.let(::IrohAdminRpcAgentDirectory)
}

/** The desktop shell's long-lived services: config, session graph, transports and controllers. */
internal data class DesktopShellCore(
    val bootstrap: DesktopConfigBootstrap,
    val confirmedHosts: ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession,
    /** Follows transport publishes too, which rebuild the graph without going through applyConfig. */
    val sessionGraph: State<SharedSessionRepositoryGraph>,
    val layout: DesktopShellLayout,
    val chatScope: CoroutineScope,
    val railPrefs: DesktopRailPrefs,
    val canvasShell: DesktopCanvasShell,
    val nucleusController: DesktopNucleusController,
    val iroh: DesktopIrohLink<IrohChannelTransport>,
    val chatController: DesktopChatController,
    val localConfig: DesktopLocalConfigState,
    /** letta-mobile-bzvro.27: per-agent notification mutes, kept in the settings store. */
    val attentionPrefs: AttentionPrefsRepository,
    /** letta-mobile-k5nbq.9: per-agent default cwd (and uu3ol's permission mode). */
    val agentDefaults: AgentDefaultsRepository?,
)

/** The per-backend panels and libraries behind the shell's destinations. */
internal data class DesktopShellPanels(
    val httpApis: DesktopHttpApis,
    /** The focused agent's server slash commands, for the composer palette. */
    val agentSlashCommands: MutableState<List<AgentSlashCommand>>,
    val subagents: DesktopSubagentRegistry,
    /** letta-mobile-bglj6.1: the docked chat's saved placement, read once per app session. */
    val chatDockGeometry: MutableState<ChatDockGeometry?>,
    /** letta-mobile-ckmub.17.5: the shared library controllers behind the shell's pages. */
    val libraries: ShellLibraryControllers,
)

/**
 * Images into the composer from the window: drag-and-drop (and whether a drag is over it). The
 * shared composer's Attach button opens its own picker.
 */
internal data class DesktopImageIntake(
    val isDragActive: State<Boolean>,
)

@Composable
internal fun rememberDesktopShellCore(): DesktopShellCore {
    val bootstrap = rememberDesktopConfigBootstrap()
    // Start each binding on the new graph even before the flow collector resumes.
    val sessionGraph = key(bootstrap.bootstrapState.sessionGraphId) {
        bootstrap.dataBindings.sessionGraphProvider.currentGraph.collectAsState()
    }
    val layout = rememberDesktopShellLayout(bootstrap.activeConfig)
    val chatScope = rememberCoroutineScope()
    val railPrefs = rememberDesktopRailPrefs(bootstrap.secureSettingsStore)
    val attentionPrefs = remember(bootstrap.secureSettingsStore) { StoredAttentionPrefs(bootstrap.secureSettingsStore) }
    val defaults = remember(bootstrap.secureSettingsStore) { StoredAgentDefaults(bootstrap.secureSettingsStore) }
    val agentDefaults = remember(defaults, bootstrap.activeConfig) {
        defaults.forBackend(bootstrap.activeConfig, ca.oculair.baken.desktop.chat.DesktopAppServerRuntimeConfig.fromProcess().serverUrl)
    }
    val canvasShell = rememberDesktopCanvasShell(chatScope)
    val nucleusController = rememberDesktopNucleusController(chatScope)
    val chatRuntime = DesktopChatRuntime(bootstrap.bootstrapState, chatScope, bootstrap.dataBindings, agentDefaults, canvasShell.sessions)
    val iroh = rememberDesktopIrohLink(bootstrap, chatRuntime)
    val chatController = rememberShellChatController(bootstrap, iroh, chatRuntime)
    val localConfig = rememberDesktopLocalConfigState(
        scope = chatScope,
        secureSettingsStore = bootstrap.secureSettingsStore,
        isLocalMode = bootstrap.activeConfig.mode == LettaConfig.Mode.LOCAL,
        onRestartRequested = chatController::retryConnection,
    )
    DesktopLocalRuntimeLifecycleEffect(chatController = chatController)
    return DesktopShellCore(
        bootstrap = bootstrap,
        confirmedHosts = remember(bootstrap.secureSettingsStore) { ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession() },
        sessionGraph = sessionGraph,
        layout = layout,
        chatScope = chatScope,
        railPrefs = railPrefs,
        canvasShell = canvasShell,
        nucleusController = nucleusController,
        iroh = iroh,
        chatController = chatController,
        localConfig = localConfig,
        attentionPrefs = attentionPrefs,
        agentDefaults = agentDefaults,
    )
}

/**
 * Collapsible capability/history sidebar (Memory/Schedules/Channels/Skills/New chat/conversation
 * history) - letta-mobile-o5m90. Distinct from the rail's expanded mode: that toggles the far-left
 * agent rail between icon and expanded modes, this hides the middle sidebar entirely. Fenced by
 * backend config id so switching backends never restores another backend's layout
 * (rememberSaveable does not survive a desktop process restart, so this goes through a real
 * persisted store).
 */
@Composable
private fun rememberDesktopShellLayout(backend: LettaConfig): DesktopShellLayout {
    val controller = rememberShellLayoutController(backend, DesktopPreferences.store)
    // The phone preview brings its own reduced-motion preset; the desktop follows the OS.
    val reducedMotion = LocalDesktopPhone.current.reducedMotionOr(remember { desktopPrefersReducedMotion() })
    val focusRequester = remember { FocusRequester() }
    // Move focus onto the surviving toggle button whenever the sidebar
    // leaves composition, so a keyboard user never loses focus into a
    // removed subtree (AC #7 focus restoration).
    val sidebarVisible = controller.state.isSidebarVisible
    LaunchedEffect(sidebarVisible) {
        if (!sidebarVisible) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    return DesktopShellLayout(controller, reducedMotion, focusRequester)
}

@Composable
private fun rememberDesktopIrohLink(
    bootstrap: DesktopConfigBootstrap,
    runtime: DesktopChatRuntime,
): DesktopIrohLink<IrohChannelTransport> {
    val config = bootstrap.activeConfig
    val generation = bootstrap.generation
    val transport = rememberIrohTransport(config, generation, runtime)
    val link = remember(transport) { DesktopIrohLink(transport) }
    SideEffect {
        if (!bootstrap.publish(generation, link)) return@SideEffect
        // letta-mobile-bzvro.37: MemFS, secrets and workspace files go through the host's relay.
        ca.oculair.baken.desktop.workspace.DesktopIrohWorkspaceRelay.transport = transport
        // Local-only controls follow the active backend, not whether the bundled runtime happens to be running.
        ca.oculair.baken.desktop.runtime.DesktopLocalNodeRoute.publish(
            config,
            ca.oculair.baken.desktop.chat.DesktopAppServerRuntimeConfig.fromProcess().serverUrl,
        )
        desktopHostAppearance.attach(transport)
    }
    LaunchedEffect(Unit) { desktopHostAppearance.run() }
    return link
}

@Composable
private fun rememberShellChatController(
    bootstrap: DesktopConfigBootstrap,
    iroh: DesktopIrohLink<IrohChannelTransport>,
    runtime: DesktopChatRuntime,
): DesktopChatController {
    return rememberDesktopChatController(
        DesktopChatControllerBindings(
            runtime = runtime,
            irohTransport = iroh.transport,
            irohAgentDirectory = iroh.agentDirectory,
            secureSettingsStore = bootstrap.secureSettingsStore,
        ),
    )
}

@Composable
internal fun rememberDesktopShellPanels(core: DesktopShellCore, chatState: DesktopChatSurfaceState): DesktopShellPanels {
    val chatScope = core.chatScope
    val sessionGraph = core.sessionGraph.value
    val httpApis = rememberDesktopHttpApis(core.iroh.transport != null, core.iroh.agentDirectory, sessionGraph.slashCommands)
    val settingsStore = core.bootstrap.secureSettingsStore
    // The MemFS browser reads through the node's workspace relay (or a developer's direct App Server), not the session graph.
    val librarySources = remember(settingsStore) { ShellLibrarySources(settingsStore, DesktopWorkspaceSources().memfs()) }
    val agentSlashCommands = remember(httpApis.slashCommandApi) {
        mutableStateOf<List<AgentSlashCommand>>(emptyList())
    }
    val subagents = rememberSubagentRegistry(
        request = SubagentRegistryRequest(
            parentScope = subagentParentScope(chatState.selectedConversation?.agentId, chatState.selectedConversationId),
            irohTransport = core.iroh.transport,
            graphSubagentRepository = sessionGraph.subagentRepository as? SubagentRepository,
        ),
    )
    return DesktopShellPanels(
        httpApis = httpApis,
        agentSlashCommands = agentSlashCommands,
        subagents = subagents,
        chatDockGeometry = rememberChatDockGeometry(DesktopPreferences.chatDock),
        libraries = rememberShellLibraryControllers(core.bootstrap.dataBindings.sessionGraphProvider, librarySources, chatScope),
    )
}

/** The window's image source for the composer: drag-and-drop while the chat shows. */
@Composable
internal fun rememberDesktopImageIntake(core: DesktopShellCore, chatShowing: Boolean): DesktopImageIntake {
    val chatController = core.chatController
    val loader = remember { DesktopImageAttachmentLoader() }
    val isDragActive = DesktopImageIngressEffect(
        DesktopImageIngressConfig(
            enabled = chatShowing,
            scope = core.chatScope,
            loader = loader,
            onImage = chatController::attachImage,
            onError = chatController::showComposerError,
        ),
    )
    return DesktopImageIntake(isDragActive = isDragActive)
}
