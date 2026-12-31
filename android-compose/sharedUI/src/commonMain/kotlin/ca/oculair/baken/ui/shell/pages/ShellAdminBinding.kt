package ca.oculair.baken.ui.shell.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ProjectSummary
import ca.oculair.baken.data.projects.ProjectFailureWords
import ca.oculair.baken.data.projects.ProjectPinStore
import ca.oculair.baken.data.projects.ProjectsPageController
import ca.oculair.baken.data.projects.ProjectsPageSources
import ca.oculair.baken.data.projects.RepositoryProjectsBackend
import ca.oculair.baken.data.projects.SettingsStoreProjectPinStore
import ca.oculair.baken.data.repository.modelcontrol.ModelControlSession
import ca.oculair.baken.data.runs.RunMonitorController
import ca.oculair.baken.data.servicecredentials.ServiceCredentialLink
import ca.oculair.baken.data.servicecredentials.ServiceCredentialReply
import ca.oculair.baken.data.servicecredentials.ServiceCredentialsClient
import ca.oculair.baken.data.servicecredentials.ServiceCredentialsController
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.session.ifSupported
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellPageErrors
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.templates.AgentTemplatesController
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsActions
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsPane
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsPage
import ca.oculair.baken.ui.modelcontrol.ProviderSettingsPages
import ca.oculair.baken.ui.modelcontrol.ServiceCredentialActions
import ca.oculair.baken.ui.modelcontrol.ServiceCredentialsBinding
import ca.oculair.baken.ui.shell.ShellAdminPages
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPageSlots
import ca.oculair.baken.ui.shell.pages.projects.projectsPageActions
import ca.oculair.baken.ui.shell.pages.runs.RunsPageState
import ca.oculair.baken.ui.shell.pages.runs.runsPageActions
import ca.oculair.baken.ui.shell.pages.templates.templatesPageActions
import ca.oculair.baken.ui.shell.shellProjectsPage
import ca.oculair.baken.ui.shell.shellProjectsUnavailablePage
import ca.oculair.baken.ui.shell.shellRunsPage
import ca.oculair.baken.ui.shell.shellTemplatesPage
import kotlinx.coroutines.flow.MutableStateFlow

/** Where project pins are kept in the host's settings store (the key desktop has always used). */
private const val PROJECT_PINS_KEY = "desktop.projects.pinned"

/**
 * The shared Runs, Templates and Projects pages (they were desktop's
 * `DesktopAdminPages`), each over its sharedLogic controller, which lives while its page is on screen and
 * is rebuilt with the session graph. Projects ride an Iroh host's relay; elsewhere the page says why.
 */
internal fun shellAdminPages(graph: SessionRepositoryGraph, host: ShellPageHost): ShellAdminPages {
    val slots = host.pages.slots
    val openSettings = { host.navigator.navigate(ShellDestination.Settings()) }
    return ShellAdminPages(
        runs = runsPage(graph, host, slots),
        templates = templatesPage(graph, host),
        projects = if (graph.capabilities.supports(SessionRoute.PROJECTS)) {
            projectsPage(graph, host, slots)
        } else {
            shellProjectsUnavailablePage(openSettings)
        },
        plugins = host.pages.plugins,
    )
}

private fun runsPage(graph: SessionRepositoryGraph, host: ShellPageHost, slots: ChannelsPageSlots) =
    ShellPageContent<ShellDestination.Runs> { destination, modifier ->
        val scope = rememberCoroutineScope()
        // letta-mobile-by4vm.13: a session that serves no runs gets no repository; the page says why.
        val controller = remember(graph) {
            RunMonitorController(graph.ifSupported(SessionRoute.RUNS) { runRepository }, scope, ShellPageErrors::message)
        }
        LaunchedEffect(controller) { controller.start() }
        val monitor by controller.state.collectAsState()
        val agentNames = rememberAgentNames(graph)
        val router = host.navigator
        val actions = remember(controller, router) {
            controller.runsPageActions { _, conversationId -> router.openConversation(ConversationId(conversationId)) }
        }
        val state = RunsPageState(monitor = monitor, agentNames = agentNames, canManageRuns = controller.canManageRuns)
        shellRunsPage(state, actions, slots).Content(destination, modifier)
    }

@Composable
private fun rememberAgentNames(graph: SessionRepositoryGraph): Map<String, String> {
    val roster = graph.ifSupported(SessionRoute.AGENTS) { agentRepository.agents } ?: return emptyMap()
    val agents by roster.collectAsState()
    return remember(agents) { agents.associate { it.id.value to it.name.ifBlank { it.id.value } } }
}

private fun templatesPage(graph: SessionRepositoryGraph, host: ShellPageHost) =
    ShellPageContent<ShellDestination.Templates> { destination, modifier ->
        val scope = rememberCoroutineScope()
        val controller = remember(graph) {
            AgentTemplatesController(
                agentRepository = graph.ifSupported(SessionRoute.AGENTS) { agentRepository },
                scope = scope,
                errorMessageMapper = ShellPageErrors::message,
            )
        }
        val state by controller.state.collectAsState()
        val router = host.navigator
        val actions = remember(controller, router) { controller.templatesPageActions { router.openAgent(AgentId(it)) } }
        shellTemplatesPage(state, actions).Content(destination, modifier)
    }

private fun projectsPage(graph: SessionRepositoryGraph, host: ShellPageHost, slots: ChannelsPageSlots) =
    ShellPageContent<ShellDestination.Projects> { destination, modifier ->
        val scope = rememberCoroutineScope()
        val pins = rememberProjectPins(host.settings, graph.backendDescriptor.backendId.value)
        val controller = remember(graph, pins) {
            ProjectsPageController(
                sources = ProjectsPageSources(backend = RepositoryProjectsBackend(graph.projectRepository), pins = pins),
                scope = scope,
                words = ProjectFailureWords.of(ShellPageErrors::message),
            )
        }
        LaunchedEffect(controller) { controller.start() }
        val state by controller.state.collectAsState()
        val router = host.navigator
        // No project-scoped chat yet: a project opens its agent's chat.
        val actions = remember(controller, router) {
            controller.projectsPageActions { project, _ -> project.agentIdOrNull()?.let(router::openAgent) }
        }
        shellProjectsPage(state, actions, slots).Content(destination, modifier)
    }

@Composable
private fun rememberProjectPins(settings: SecureSettingsStore, source: String): ProjectPinStore =
    remember(settings, source) { SettingsStoreProjectPinStore(settings, PROJECT_PINS_KEY, MutableStateFlow(source)) }

private fun ProjectSummary.agentIdOrNull(): AgentId? = lettaAgentId?.value?.takeIf { it.isNotBlank() }?.let(::AgentId)

/**
 * Providers: the shared settings pane over the host's [session], the
 * one its model picker and Models sheet read, so a change here shows there at once.
 * Its Services page reads the host's service credentials over [transport]; it
 * shows only while the host keeps them, and nothing of it is stored here.
 */
internal fun shellProvidersPage(session: ModelControlSession, transport: IChannelTransport): ShellPageContent<ShellDestination.Providers> =
    shellProvidersPage(session, transport) { ProviderSettingsPage.ACCOUNTS }

internal fun shellProvidersPage(
    session: ModelControlSession,
    transport: IChannelTransport,
    initialPage: () -> ProviderSettingsPage,
) = ShellPageContent<ShellDestination.Providers> { destination, modifier ->
    val scope = rememberCoroutineScope()
    val controller = remember(session) { session.managementController(scope) }
    LaunchedEffect(controller) { controller.refresh() }
    val state by controller.state.collectAsState()
    val actions = remember(controller) { ProviderSettingsActions.bind(controller) }
    val services = rememberServiceCredentials(transport)
    val initial = remember(destination) { initialPage() }
    ProviderSettingsPane(state = state, actions = actions, modifier = modifier, pages = ProviderSettingsPages(initial, services))
}

/**
 * The Services page over [transport], or null while the connected host keeps no service credentials.
 * The list is read again each time the host connection becomes ready, so a page opened before the
 * host was ready shows Services without being left and re-entered.
 */
@Composable
internal fun rememberServiceCredentials(transport: IChannelTransport): ServiceCredentialsBinding? {
    val scope = rememberCoroutineScope()
    val controller = remember(transport) {
        val link = ServiceCredentialLink { method, params ->
            val response = transport.adminRpc(method = method, path = "", body = params.toString())
            ServiceCredentialReply(response.success, response.result, response.error)
        }
        val client = ServiceCredentialsClient(link) { transport.hostCapabilities }
        ServiceCredentialsController(client, scope)
    }
    val connected = transport.state.collectAsState().value is ChannelTransportState.Connected
    LaunchedEffect(controller, connected) { if (connected) controller.refresh() }
    val state by controller.state.collectAsState()
    val actions = remember(controller) { ServiceCredentialActions.bind(controller) }
    return if (state.supported) ServiceCredentialsBinding(state, actions) else null
}
