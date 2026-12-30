package ca.oculair.baken.ui.navigation

import ca.oculair.baken.data.shell.CurrentFocusInputs
import ca.oculair.baken.data.shell.CurrentFocusChatMode
import ca.oculair.baken.data.shell.CurrentFocus
import ca.oculair.baken.data.shell.CurrentFocusSnapshot
import ca.oculair.baken.feature.chat.screen.WorkspaceChatStoreOwner
import ca.oculair.baken.feature.chat.screen.SharedNavDrawerViewModel
import ca.oculair.baken.data.session.SessionGraph
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.util.attr
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import ca.oculair.baken.AppLaunchTarget
import ca.oculair.baken.data.a2ui.A2uiAction
import ca.oculair.baken.data.chat.runtime.ChatScreenStatus
import ca.oculair.baken.data.model.backendConnectionStatus
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.di.pluginViewsOf
import ca.oculair.baken.feature.chat.screen.shared.ChatCanvasSlot
import ca.oculair.baken.feature.chat.screen.shared.LocalChatCanvasSlot
import ca.oculair.baken.ui.screens.agenteditor.androidAgentEditorHost
import ca.oculair.baken.ui.screens.config.SettingsDestinations
import ca.oculair.baken.ui.screens.config.androidSettingsPage
import ca.oculair.baken.ui.screens.systemaccess.SystemAccessDashboardScreen
import ca.oculair.baken.ui.shell.pages.ShellHomeConnection
import ca.oculair.baken.ui.shell.pages.ShellHomeHost
import ca.oculair.baken.ui.shell.pages.ShellHostPages
import ca.oculair.baken.ui.shell.pages.ShellPageFocus
import ca.oculair.baken.ui.shell.pages.ShellPageHost
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPageSlots
import ca.oculair.baken.ui.shell.pages.home.HomeConnectionState
import ca.oculair.baken.ui.shell.pages.home.HomePageOptions
import ca.oculair.baken.ui.shell.pages.plugins.rememberPluginsEntry
import ca.oculair.baken.util.Telemetry
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * letta-mobile-bglj6.1: the conversation's own board under the shared chat page. Its share and
 * back act on that page (attach to the draft, expand the chat), not on navigation.
 */
private val AppChatCanvasSlot = ChatCanvasSlot { target, actions, chromeTopInset ->
    // No board before the first send; then the shared frame picks it (the host's mount by id, else the conversation's own).
    val canvasKey = ca.oculair.baken.ui.chat.surface.chatCanvasKey(
        target.conversationId, ca.oculair.baken.ui.canvas.boards.LocalCanvasBoardGeneration.current,
    )
    if (canvasKey == null) {
        ca.oculair.baken.ui.chat.surface.ChatCanvasPlaceholder()
    } else {
        androidx.compose.runtime.key(canvasKey) {
            ca.oculair.baken.ui.canvas.mount.ConversationCanvasFrame(target.mountTarget) { mounted ->
                ca.oculair.baken.ui.screens.canvas.CanvasScreen(
                    canvasId = mounted?.value.orEmpty(),
                    conversationId = target.conversationId,
                    agentId = target.agentId,
                    // The canvas is the page: no title bar or back arrow, just its actions pill.
                    onNavigateBack = null,
                    onShareToChat = actions::shareToChat,
                    viewModel = hiltViewModel(key = mounted?.let { "$canvasKey:${it.value}" } ?: canvasKey),
                    showTitle = false,
                    // Under the chat's floating header (where one shows); in the phone's canvas mode its actions sit at its foot.
                    chromeTopInset = chromeTopInset,
                    // A chat card's "Show on canvas" frames its artifact on this board (bglj6.13).
                    cameraRequest = actions.camera,
                )
            }
        }
    }
}

private fun androidx.navigation.NavGraphBuilder.appCanvasGraph(navController: NavHostController) {
    // letta-mobile-swup: slide-up "card lifts" transition. Forward plays
    // slideInVertically (canvas rises from the bottom edge where the
    // prompt card lives); back plays slideOutVertically in reverse so the
    // canvas appears to collapse back into the card. Fades sit underneath
    // so the chat fades out gently under the rising canvas instead of
    // popping. ~280ms is the "Meridian" tween for medium surface changes
    // — long enough to read the lift, short enough not to feel like a
    // separate navigation event.
    composable<CanvasRoute>(
        enterTransition = {
            slideInVertically(
                animationSpec = tween(280),
                initialOffsetY = { it },
            ) + fadeIn(animationSpec = tween(140))
        },
        exitTransition = {
            fadeOut(animationSpec = tween(140))
        },
        popEnterTransition = {
            fadeIn(animationSpec = tween(140))
        },
        popExitTransition = {
            slideOutVertically(
                animationSpec = tween(280),
                targetOffsetY = { it },
            ) + fadeOut(animationSpec = tween(140))
        },
    ) { backStackEntry ->
        val route = backStackEntry.toRoute<CanvasRoute>()
        val coroutineScope = rememberCoroutineScope()
        val shareRecipient = route.shareRecipient
        ca.oculair.baken.ui.screens.canvas.CanvasScreen(
            canvasId = route.canvasId,
            conversationId = route.conversationId,
            agentId = route.agentId,
            onNavigateBack = { navController.popBackStack() },
            onShareToChat = shareRecipient?.let { recipient -> { bytes: ByteArray, mimeType: String ->
                val result = ca.oculair.baken.data.canvas.CanvasShare.packageForChat(
                    bytes,
                    ca.oculair.baken.data.canvas.CanvasMimeType.fromValue(mimeType),
                )
                result.onSuccess { image ->
                    // The scope dies with this destination, so leaving before the image is in
                    // the staging queue would cancel the hand-off; navigate only once it landed.
                    coroutineScope.launch {
                        val target = ca.oculair.baken.data.canvas.CanvasConversationTarget(recipient)
                        ca.oculair.baken.data.canvas.CanvasShare.stageForConversation(target, image)
                        navController.popBackStack()
                    }
                }.onFailure {
                    navController.popBackStack()
                }
            } },
        )
    }
}

/** The settings the workspace's start page and backend layout are read from. */
@HiltViewModel
class NavViewModel @Inject constructor(private val settingsRepository: ISettingsRepository) : ViewModel() {
    val activeConfig: StateFlow<LettaConfig?> = settingsRepository.activeConfig

    internal fun startDestination() = resolveStartDestination(
        hasConfig = settingsRepository.activeConfig.value != null,
        initialTarget = null, restoredChatSelection = null, fallbackAgentId = null,
    )
}

/** The shared workspace, with Android scanner, pairing, system-access and board routes above it. */
@Composable
fun AppNavGraph(
    navController: NavHostController = rememberNavController(),
    notificationTarget: AppLaunchTarget? = null,
    onNotificationTargetConsumed: () -> Unit = {},
) {
    val navViewModel: NavViewModel = hiltViewModel()
    val activeConfig by navViewModel.activeConfig.collectAsStateWithLifecycle()
    // Decided once: a new start page would replace the workspace (see resolveStartDestination).
    val start = remember { navViewModel.startDestination() }
    // letta-mobile-bglj6.1: the shared chat page docks under the conversation's canvas; the
    // canvas screen lives here in :app, so it is handed to feature-chat as a slot.
    androidx.compose.runtime.CompositionLocalProvider(LocalChatCanvasSlot provides AppChatCanvasSlot) {
        NavHost(navController = navController, startDestination = ShellWorkspaceRoute) {
            composable<ShellWorkspaceRoute> {
                AndroidShellWorkspace(
                    start = start,
                    config = activeConfig,
                    exits = androidShellExits(navController),
                    launch = AndroidShellLaunch(notificationTarget, onNotificationTargetConsumed) {
                        navController.navigate(PairingScanRoute)
                    },
                )
            }
            pairingRoutes(navController)
            composable<SystemAccessRoute> {
                SystemAccessDashboardScreen(
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToPairingScan = { navController.navigate(PairingScanRoute) },
                    onNavigateToPairDevice = { navController.navigate(PairingInviteRoute) },
                )
            }
            composable<CanvasDebugRoute> {
                ca.oculair.baken.ui.canvas.CanvasWorkspace(
                    initialJson = ca.oculair.baken.ui.canvas.CanvasSamples.buildCycleJson,
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            appCanvasGraph(navController)
        }
    }
}

/** Where the workspace leaves for Android's own screens. */
private fun androidShellExits(navController: NavHostController) = AndroidShellExits(
    openCanvas = { agentId, conversationId, shareRecipient ->
        navController.navigate(CanvasRoute(conversationId = conversationId, agentId = agentId, shareRecipient = shareRecipient))
    },
    openCanvasById = { canvasId -> navController.navigate(CanvasRoute(canvasId = canvasId)) },
    settings = SettingsDestinations(
        onSystemAccess = { navController.navigate(SystemAccessRoute) },
        onCanvasDebug = { navController.navigate(CanvasDebugRoute) },
        onScanToConnect = { navController.navigate(PairingScanRoute) },
    ),
)

/** Android bindings for shared chat, settings, plugins, Home and agent-editor pages. */
@Composable
internal fun androidPageHost(shell: WorkspaceShell): ShellPageHost {
    val workspace = shell.workspace
    val sources = shell.drawerModel.sources
    val agents by shell.drawerModel.agents.collectAsStateWithLifecycle()
    val focused = workspace.focusedAgentId
    val connection = rememberAndroidConnection(shell)
    val context = LocalContext.current
    val plugins = remember(context) { pluginViewsOf(context) }
    val settings = shell.exits.settings.copy(
        onProviders = { workspace.navigate(ShellDestination.Providers) },
        onPlugins = rememberPluginsEntry(plugins) { workspace.navigate(ShellDestination.Plugins) },
    )
    return ShellPageHost(
        navigator = shell.navigator,
        focus = ShellPageFocus(focused, agents.firstOrNull { it.id == focused }?.name),
        pages = ShellHostPages(
            chat = androidChatPage(shell),
            settings = androidSettingsPage(
                onBack = { workspace.navigate(ShellDestination.Home) },
                destinations = settings,
                connection = { connection },
            ),
            plugins = androidPluginsPage(plugins, onBack = { workspace.navigate(ShellDestination.Settings()) }),
            slots = ChannelsPageSlots.Material,
            fallback = androidWaitingPage(shell, connection),
            connected = connection is BackendConnectionStatus.Connected,
        ),
        home = ShellHomeHost(
            // The workspace header's search searches Home while it shows.
            options = HomePageOptions(showSearch = false, touch = true),
            connection = connection.homeHero(onRetry = { sources.sessions.rebuild() }),
            onA2uiAction = ::dropUnroutableA2uiAction,
        ),
        agentEditor = androidAgentEditorHost(shell.drawerModel),
        modelControl = sources.modelControl,
        settings = sources.library.settings,
    )
}

/** The backend's state as the shared pages show it: none configured, failed, or there. */
@Composable
internal fun rememberAndroidConnection(shell: WorkspaceShell): BackendConnectionStatus {
    val error by shell.drawerModel.sources.sessions.sessionError.collectAsStateWithLifecycle()
    return backendConnectionStatus(shell.config, error ?: shell.roster?.exceptionOrNull(), shell.roster?.isSuccess == true)
}

/** Home's connection hero until the backend is there; null once it is. */
private fun BackendConnectionStatus.homeHero(onRetry: () -> Unit): ShellHomeConnection? {
    val status = when (this) {
        BackendConnectionStatus.Unconfigured -> ChatScreenStatus.ConfigNeeded(null)
        BackendConnectionStatus.Connecting -> ChatScreenStatus.Loading
        is BackendConnectionStatus.Failed -> ChatScreenStatus.BackendOffline(message)
        is BackendConnectionStatus.Connected -> return null
    }
    return ShellHomeConnection(HomeConnectionState(status, (this as? BackendConnectionStatus.Failed)?.message), onRetry)
}

/** No transport carries a Home card's A2UI action on Android yet (as on desktop): it is logged and dropped. */
private fun dropUnroutableA2uiAction(action: A2uiAction) {
    Telemetry.event(
        "AndroidA2ui", "action.unroutable",
        "surfaceId" attr action.surfaceId, "name" attr action.name,
        level = Telemetry.Level.WARN,
    )
}

/** Bind the captured session; arbitrate startup before consuming a pending saved envelope. */
internal fun bindAndroidFocus(
    workspace: ShellWorkspaceState, graph: SessionGraph, source: String,
    port: AndroidShellChatPort, drawerModel: SharedNavDrawerViewModel,
    config: LettaConfig?, focusInputs: CurrentFocusInputs?,
) {
    if (source != AndroidShellChatPort.sourceKey(graph)) {
        port.sourceChanged()
        WorkspaceChatStoreOwner.bindSource(drawerModel, source)
        return
    }
    val saved = workspace.snapshotOrPending()
    val changed = workspace.sourceKey != source || workspace.sourceGeneration != graph.id
    val inputs = focusInputs?.takeIf { WorkspaceChatStoreOwner.claimInputs(drawerModel, it) } ?: CurrentFocusInputs(source)
    val initial = CurrentFocusSnapshot(source, CurrentFocus("settings"))
    val startup = (if (config == null) inputs.copy(deepLink = null, explicitRoute = initial, settingsSeed = null) else inputs)
        .copy(sourceKey = source, restored = saved ?: inputs.restored)
    val unbound = workspace.sourceKey == null
    val initializedEntry = unbound && initializeAndroidFocus(workspace, startup)
    workspace.bindSource(source, graph.id)
    if (changed) port.sourceChanged()
    WorkspaceChatStoreOwner.bindSource(drawerModel, source)
    val newEntry = initializedEntry || !unbound && initializeAndroidFocus(workspace, startup)
    if (newEntry && workspace.currentFocus.chatMode == CurrentFocusChatMode.New) {
        port.startNewChat(workspace.currentFocus.agentId)
    }
    WorkspaceChatStoreOwner.rebindRetained(drawerModel, workspace, retainRequest = !newEntry) { agent, conversation ->
        port.open(agent, conversation)
    }
}
internal class AndroidShellExits(
    val openCanvas: (agentId: String?, conversationId: String?, shareRecipient: String?) -> Unit,
    val openCanvasById: (canvasId: String) -> Unit,
    val settings: ca.oculair.baken.ui.screens.config.SettingsDestinations)
