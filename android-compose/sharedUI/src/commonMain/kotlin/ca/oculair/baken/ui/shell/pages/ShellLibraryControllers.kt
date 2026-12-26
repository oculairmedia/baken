package ca.oculair.baken.ui.shell.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.channel.ChannelsPageController
import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.data.home.SessionHomePageSource
import ca.oculair.baken.data.home.SettingsStoreHomePinStore
import ca.oculair.baken.data.memory.graph.MemoryPageController
import ca.oculair.baken.data.memory.memfs.MemfsPageController
import ca.oculair.baken.data.memory.memfs.MemfsSource
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.clientstore.AgentPinSession
import ca.oculair.baken.data.pins.shared.SharedAgentPins
import ca.oculair.baken.data.pins.shared.channelAgentPinsLink
import ca.oculair.baken.data.session.pins.pinSource
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcAgentDirectory
import ca.oculair.baken.data.repository.iroh.IrohSkillsApi
import ca.oculair.baken.data.schedules.RepositoryCronScheduleSource
import ca.oculair.baken.data.schedules.ScheduleLibraryController
import ca.oculair.baken.data.schedules.ScheduleRecordSources
import ca.oculair.baken.data.schedules.fleet.ScheduleFleetController
import ca.oculair.baken.data.schedules.fleet.ScheduleFleetPolicy
import ca.oculair.baken.data.schedules.fleet.ScheduleFleetSources
import ca.oculair.baken.data.schedules.runs.CronRunHistory
import ca.oculair.baken.data.schedules.runs.LeaseHistory
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.session.SessionRepositoryGraphProvider
import ca.oculair.baken.data.session.ifSupported
import ca.oculair.baken.data.shell.ShellHomeShortcuts
import ca.oculair.baken.data.shell.ShellPageErrors
import ca.oculair.baken.data.shell.ShellPageKind
import ca.oculair.baken.data.skills.SkillsCatalogController
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.tools.ToolLibraryController
import kotlinx.coroutines.CoroutineScope

/** The session graph the shell's pages read: one provider per window (desktop) or tab (web). */
typealias ShellGraphProvider = SessionRepositoryGraphProvider<out SessionRepositoryGraph>

/**
 * What the library controllers read besides the session graph: the device's settings store (Home's
 * pins) and where the agent's MemFS files come from (an App Server session the host dials).
 */
class ShellLibrarySources(
    val settings: SecureSettingsStore,
    val memfs: MemfsSource,
)

/**
 * The controllers behind the shell's library pages (they were desktop's
 * `DesktopLibraryControllers`). The per-session ones are rebuilt with each session graph; Home and
 * MemFS follow the provider's current graph themselves.
 */
class ShellLibraryControllers(
    val memory: MemoryPageController,
    val schedules: ScheduleLibraryController,
    val channels: ChannelsPageController,
    val tools: ToolLibraryController,
    val skills: SkillsCatalogController,
    val home: HomePageController,
    val memfs: MemfsPageController,
    /** Every agent's schedules, which the Schedules page shows while no agent is focused. */
    val scheduleFleet: ScheduleFleetController,
) {
    internal var memoryPositions = mutableMapOf<String, ca.oculair.baken.data.memory.graph.MemoryGraphLayout>()
}

/** The controllers over one graph generation; each is built from the shared controller classes. */
internal object ShellLibraryFactory {
    fun memory(provider: ShellGraphProvider, scope: CoroutineScope): MemoryPageController =
        MemoryPageController.forSession(provider, scope, ShellPageErrors::memory)

    /** Only an Iroh host relays schedules; the session's capabilities say so up front. */
    fun schedules(graph: SessionRepositoryGraph, scope: CoroutineScope): ScheduleLibraryController =
        ScheduleLibraryController(
            agentRepository = graph.agentRepository,
            scheduleRepository = graph.scheduleRepository,
            scope = scope,
            cronSource = graph.ifSupported(SessionRoute.SCHEDULES) { cronRepository }
                ?.let(::RepositoryCronScheduleSource),
            errorMessageMapper = ShellPageErrors::message,
            scheduleAdminUnavailableMatcher = ShellPageErrors::isNotServed,
            nativeScheduleRoute = graph.capabilities.supports(SessionRoute.SCHEDULES),
            recordSources = ScheduleRecordSources(
                runHistory = CronRunHistory(graph.channelTransport)::load,
                leases = LeaseHistory(graph.channelTransport)::load,
            ),
        )

    /** The Schedules page with no agent focused: the same sources as [schedules], read for every agent. */
    fun scheduleFleet(graph: SessionRepositoryGraph, scope: CoroutineScope): ScheduleFleetController =
        ScheduleFleetController(
            ScheduleFleetSources(
                agents = graph.agentRepository,
                schedules = graph.scheduleRepository,
                crons = graph.ifSupported(SessionRoute.SCHEDULES) { cronRepository }?.let(::RepositoryCronScheduleSource),
                runHistory = CronRunHistory(graph.channelTransport)::load,
            ),
            ScheduleFleetPolicy(
                errorMessage = ShellPageErrors::message,
                nativeUnavailable = ShellPageErrors::isNotServed,
                nativeRoute = graph.capabilities.supports(SessionRoute.SCHEDULES),
            ),
            scope,
        )

    fun channels(provider: ShellGraphProvider, scope: CoroutineScope): ChannelsPageController =
        ChannelsPageController.forSession(provider, scope)

    fun tools(graph: SessionRepositoryGraph, scope: CoroutineScope): ToolLibraryController =
        ToolLibraryController(graph.toolRepository, graph.mcpServerRepository, scope, ShellPageErrors::tools)

    /** The skill registry rides an Iroh host's `admin_rpc`; elsewhere the catalog reports itself unavailable. */
    fun skills(graph: SessionRepositoryGraph, scope: CoroutineScope): SkillsCatalogController {
        val api = graph.ifSupported(SessionRoute.SKILLS) { IrohSkillsApi(IrohAdminRpcAgentDirectory(channelTransport)) }
        return SkillsCatalogController(api, scope)
    }

    fun home(provider: ShellGraphProvider, settings: SecureSettingsStore, scope: CoroutineScope): HomePageController =
        HomePageController(
            source = SessionHomePageSource(sessionGraphProvider = provider, scope = scope),
            pins = SettingsStoreHomePinStore(
                settings, ShellHomeShortcuts.defaultPins, ShellHomeShortcuts.PIN_STORAGE_KEY, provider.pinSource(),
            ),
            scope = scope,
            config = ShellHomeShortcuts.config,
        )
}

/**
 * The shell's library controllers over [provider], started while they are in composition and closed
 * when they leave it (a new graph replaces the per-session ones).
 */
@Composable
fun rememberShellLibraryControllers(
    provider: ShellGraphProvider,
    sources: ShellLibrarySources,
    scope: CoroutineScope,
): ShellLibraryControllers {
    val graph by provider.currentGraph.collectAsState()
    val generation = graph.id
    val controllers = ShellLibraryControllers(
        memory = remember(generation, scope) { ShellLibraryFactory.memory(provider, scope) },
        schedules = remember(generation, scope) { ShellLibraryFactory.schedules(graph, scope) },
        channels = remember(generation, scope) { ShellLibraryFactory.channels(provider, scope) },
        tools = remember(generation, scope) { ShellLibraryFactory.tools(graph, scope) },
        skills = remember(generation, scope) { ShellLibraryFactory.skills(graph, scope) },
        home = remember(provider, sources.settings, scope) { ShellLibraryFactory.home(provider, sources.settings, scope) },
        memfs = remember(sources.memfs, scope) { MemfsPageController(sources.memfs, scope) },
        scheduleFleet = remember(generation, scope) { ShellLibraryFactory.scheduleFleet(graph, scope) },
    )
    controllers.memoryPositions = remember(controllers.memory) { mutableMapOf() }
    LaunchedEffect(controllers.home, graph) {
        val pins = controllers.home.objectPins ?: return@LaunchedEffect
        val session = AgentPinSession(
            graph.backendDescriptor.backendId,
            sources.settings,
            SharedAgentPins(channelAgentPinsLink(graph.channelTransport)),
        )
        if (provider.current === graph) pins.followAgents(session)
    }
    ShellLibraryLifecycles(controllers)
    return controllers
}

@Composable
private fun ShellLibraryLifecycles(controllers: ShellLibraryControllers) {
    StartedWhileComposed(controllers.memory) { it.start() }
    StartedWhileComposed(controllers.schedules) { it.start() }
    StartedWhileComposed(controllers.channels) { it.start() }
    StartedWhileComposed(controllers.tools) { it.start() }
    StartedWhileComposed(controllers.skills) {}
    StartedWhileComposed(controllers.home) { it.start() }
    StartedWhileComposed(controllers.memfs) { it.start() }
    StartedWhileComposed(controllers.scheduleFleet) {}
}

@Composable
private fun <T : AutoCloseable> StartedWhileComposed(controller: T, start: (T) -> Unit) {
    LaunchedEffect(controller) { start(controller) }
    DisposableEffect(controller) { onDispose { controller.close() } }
}

/**
 * The page on screen follows the focused [agent]: Memory and Schedules select it, or with no agent
 * focused show the whole fleet (so no earlier agent's state lingers), and Skills loads its installed
 * set whenever the page opens or the agent changes.
 */
@Composable
internal fun ShellLibraryFocusEffects(controllers: ShellLibraryControllers, page: ShellPageKind, agent: AgentId?) {
    LaunchedEffect(controllers.memory, page, agent) {
        if (page == ShellPageKind.Memory) controllers.memory.follow(agent)
    }
    LaunchedEffect(controllers.schedules, controllers.scheduleFleet, page, agent) {
        if (page == ShellPageKind.Schedules) controllers.followSchedules(agent)
    }
    LaunchedEffect(controllers.skills, page, agent) {
        if (page == ShellPageKind.Skills) controllers.skills.reload(agent?.value)
    }
}

/** Shows [agent]'s memory, or every agent's when none is focused. */
private fun MemoryPageController.follow(agent: AgentId?) {
    if (agent == null) selectFleet() else selectAgent(agent.value)
}

/** Shows [agent]'s schedules, or reads every agent's when none is focused. */
private fun ShellLibraryControllers.followSchedules(agent: AgentId?) {
    if (agent == null) scheduleFleet.refresh() else schedules.selectAgent(agent.value)
}
