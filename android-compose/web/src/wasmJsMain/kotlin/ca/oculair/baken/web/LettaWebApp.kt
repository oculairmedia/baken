package ca.oculair.baken.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.model.isIrohBackendUrl
import ca.oculair.baken.data.shell.SessionShellChatPort
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.ui.pairing.browser.BrowserSignInGate
import ca.oculair.baken.ui.host.ProvideAdaptivePointerHost
import ca.oculair.baken.ui.mascot.frame.ProvideFrameMascots
import ca.oculair.baken.ui.mascot.rememberMascotRegistry
import ca.oculair.baken.ui.shell.pages.ShellHomeBackendFleetEffect
import ca.oculair.baken.ui.shell.pages.rememberShellLibraryControllers
import ca.oculair.baken.ui.shell.rememberShellWorkspaceState
import ca.oculair.baken.data.node.placement.remote.RemotePlacementViewBindings
import ca.oculair.baken.data.node.placement.remote.RemotePlacementViewClient
import ca.oculair.baken.ui.shell.execution.LocalExecutionPickers
import ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource
import ca.oculair.baken.ui.shell.workspace.LettaShellWorkspace
import ca.oculair.baken.ui.shell.workspace.ReportCompositionPasses
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderBinding
import ca.oculair.baken.ui.shell.workspace.rememberCoarseNow
import ca.oculair.baken.ui.shell.workspace.rememberShellWorkspaceHost
import ca.oculair.baken.ui.shell.workspace.rememberShellLayoutController
import ca.oculair.baken.ui.shell.workspace.rememberShellWorkspaceHeader
import ca.oculair.baken.ui.theme.HighContrastPreference
import ca.oculair.baken.ui.theme.LocalHighContrastPreference
import ca.oculair.baken.ui.theme.HostAppearanceTheme
import ca.oculair.baken.ui.shell.conversations.rememberShellTimelineChat
import ca.oculair.baken.web.data.WebPairedHostStore
import ca.oculair.baken.web.mascot.RiveCanvasRenderer
import kotlinx.coroutines.launch

/** Bootstrap browser bindings around the shared shell. */
@Composable
fun LettaWebApp(telemetry: ca.oculair.baken.util.TelemetryRecorder) {
    val scope = rememberCoroutineScope()
    val app = remember { WebApp(scope).also { ca.oculair.baken.util.flight.recordFlightInMemory(telemetry, scope, "web") } }
    val highContrastPreference = remember(app) { HighContrastPreference(app.storage.settings) }
    val backend = app.backend
    val workspace = rememberShellWorkspaceState(ShellDestination.Chat())
    val config = backend.config.value
    val layout = rememberShellLayoutController(config, app.storage.settings)
    val shell = remember(workspace, layout) {
        SessionShellChatPort().let { WebShell(ShellWorkspaceNavigator(workspace, it), backend, it, layout) }
    }
    val connection by app.gateway.state.collectAsState()
    LaunchedEffect(config.serverUrl, config.accessToken, config.mode, backend.rosterRequest.intValue) {
        backend.loadRoster(app.gateway, workspace)
    }
    LaunchedEffect(config.serverUrl) { app.storage.followCanvasHost(app.gateway.canvasRelay, isIrohBackendUrl(config.serverUrl)) }
    val browserRoute = remember(workspace) { BrowserRouteBinding(workspace) }
    DisposableEffect(browserRoute) { onDispose(browserRoute.start()) }
    LaunchedEffect(browserRoute, workspace.route) { browserRoute.publish(workspace.route) }
    val controllers = rememberShellLibraryControllers(app.gateway.sessionGraphProvider, app.services.sources, scope)
    val home by controllers.home.state.collectAsState()
    val chat = rememberShellTimelineChat(webTimelineChat(app, shell, connection, home))
    SideEffect { shell.chat.owner = chat.owner }
    LaunchedEffect(Unit) { startWebMemoryPressure() }
    val graph by app.gateway.sessionGraphProvider.currentGraph.collectAsState()
    ShellHomeBackendFleetEffect(controllers.home, chat.list.state.conversations, backend.agents.value)
    val onRosterChanged: () -> Unit = { scope.launch { backend.reloadRoster(graph, workspace) } }
    val hosts = remember(backend) { WebPairedHostStore(backend.config, app.settingsStore) }
    val pairing = remember(backend, workspace, scope) {
        WebPairingPorts(backend, workspace, hosts, app.gateway.adminRpc, scope, app.gateway::hostCapabilities)
    }
    val settings = webSettingsServices(backend.config, app.settingsStore, app.gateway, pairing)
    val page = WebPageInputs(chat, connection, app.canvas, settings, WebPagesSession(graph, controllers, app.services, onRosterChanged))
    val header = rememberShellWorkspaceHeader(ShellWorkspaceHeaderBinding(shell.navigator, layout, webSearch(shell, page), chat.list::tab))
    val host = rememberShellWorkspaceHost(page, Triple(shell, chat.owner, chat.list.state)) { webWorkspaceHost(shell, it) }
    val remotePlacement = remember(app.gateway.adminRpc) {
        RemotePlacementViewBindings(RemotePlacementViewClient(app.gateway.adminRpc))
    }
    CompositionLocalProvider(
        LocalHighContrastPreference provides highContrastPreference,
        LocalAgentReplicationSource provides remotePlacement.replicationSource,
        LocalExecutionPickers provides remotePlacement.executionPickers,
    ) {
        HostAppearanceTheme(app.gateway.hostAppearance) {
            ProvideAdaptivePointerHost {
                ProvideFrameMascots(remember { RiveCanvasRenderer() }, rememberMascotRegistry(backend.agents.value)) {
                    ReportCompositionPasses("workspace root", enabled = pagePerfRequested)
                    BrowserSignInGate(config.serverUrl, hosts, remember(pairing) { WebSignInBinding(pairing) }, shell.navigator) {
                        LettaShellWorkspace(
                            shell.workspaceState(page, header, rememberCoarseNow().value, layout.workspaceLayout()),
                            host, mailboxRpc = app.gateway.adminRpc,
                        )
                    }
                }
            }
        }
    }
}
