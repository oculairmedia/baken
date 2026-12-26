package ca.oculair.baken.data.session.graph

import ca.oculair.baken.data.backend.AppServerRouteUnavailable
import ca.oculair.baken.data.backend.SessionCapabilities
import ca.oculair.baken.data.backend.SessionPlatform
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.SessionRouteMatrix
import ca.oculair.baken.data.context.ContextReadingSnapshots
import ca.oculair.baken.data.context.ContextTokenReadings
import ca.oculair.baken.data.model.BackendKind
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.ActiveConfigSettingsRepository
import ca.oculair.baken.data.repository.ScheduleRepository
import ca.oculair.baken.data.repository.StepRepository
import ca.oculair.baken.data.repository.api.IAgentBlockRepository
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.repository.api.IScheduleRepository
import ca.oculair.baken.data.repository.appserver.AppServerAgentBlockRepository
import ca.oculair.baken.data.repository.appserver.AppServerAgentRepository
import ca.oculair.baken.data.repository.appserver.DefaultAppServerLocalRepositoryTransport
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcAgentDirectory
import ca.oculair.baken.data.repository.iroh.IrohAgentRepository
import ca.oculair.baken.data.repository.iroh.IrohScheduleRepository
import ca.oculair.baken.data.repository.routedBackendKind
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Where a host's App Server sessions come from. [clientFor] is the session
 * a backend of that kind is read over (the bundled runtime's, a dialled App Server's), or null where
 * this host cannot reach one (a browser has no bundled runtime).
 */
fun interface HostAppServerClients {
    fun clientFor(kind: BackendKind): (suspend () -> AppServerClient)?
}

/** What one graph generation binds: the backend, how the host reaches it, and what survives a restart. */
class HostSessionBinding(
    val platform: SessionPlatform,
    val config: LettaConfig?,
    val appServerClients: HostAppServerClients,
    val channelTransport: IChannelTransport = NoOpChannelTransport(),
    val irohAgentDirectoryProvider: () -> IrohAdminRpcAgentDirectory? = { null },
    /** Where the context chip's last readings survive a restart. */
    val contextReadingSnapshots: ContextReadingSnapshots? = null,
)

/**
 * The repositories a desktop or browser session binds itself,
 * one copy for both (it was desktop's `DesktopRepositoryAdapters`). A node (an Iroh host, or the
 * desktop's own node for the bundled runtime) serves the admin set over `admin_rpc`; a ws:// App
 * Server the host dials directly serves agents and memory. Everything else is its shared
 * absent-route form.
 */
@Suppress("NoDetachedCoroutineLifecycle")
internal class HostRepositoryAdapters(binding: HostSessionBinding) {
    private val channelTransport = binding.channelTransport

    // Mode is authoritative: LOCAL never binds a remote Iroh host even if serverUrl still carries a leftover
    // iroh:// ticket. A node session (an Iroh node, or the desktop's own node for LOCAL) serves the admin set.
    private val backendKind = binding.config.routedBackendKind()
    private val irohMode = binding.config != null && SessionRouteMatrix.attachesThroughNode(binding.platform, backendKind)
    private val servedKind = hostServedKind(binding.config)

    /**
     * What this session serves — the host's row of the
     * [ca.oculair.baken.data.backend.SessionRouteMatrix]. The bindings below decide independently;
     * the shared matrix test holds the two together.
     */
    val capabilities: SessionCapabilities = SessionCapabilities.forSession(
        platform = binding.platform,
        kind = servedKind,
        hostCapabilities = { channelTransport.hostCapabilities },
    )

    /** True when this session's admin surfaces ride an Iroh host's relays (skills, slash commands). */
    val servesIrohRelays: Boolean get() = irohMode

    // letta-mobile-ckmub.4: every non-Iroh backend is an App Server this host dials directly; its
    // agents and memory are read over that session.
    private val appServerClient = binding.appServerClients
        .clientFor(backendKind)
        .takeIf { !irohMode && servedKind != null }
    private val transportBoundJob = SupervisorJob()
    private val transportBoundScope = CoroutineScope(transportBoundJob + Dispatchers.Default)

    // The Iroh agent roster follows the host's agent_updated pushes (and refreshes on reconnect) on
    // the transport-bound scope, so changes made on another device show without a restart.
    private val irohAgentRepository = if (irohMode) {
        IrohAgentRepository(binding.irohAgentDirectoryProvider, channelTransport, transportBoundScope)
    } else {
        null
    }

    // letta-mobile-by4vm.87/.103: the admin repositories Android builds too. Only an Iroh host serves
    // them; anywhere else they are their absent-route form.
    private val admin = SharedSessionGraph.adminRepositories(
        transport = channelTransport,
        settings = if (irohMode) ActiveConfigSettingsRepository(binding.config) else null,
    )

    // letta-mobile-by4vm.24: built by the shared graph builder, as Android's are. The Background
    // tasks panel has a "Finished" section, so it lists every subagent.
    val transportBound = SharedSessionGraph.transportBound(
        transport = channelTransport,
        scope = transportBoundScope,
        snapshots = binding.contextReadingSnapshots,
        subagents = SubagentListing.ALL,
        clientProvider = appServerClient,
    )

    /** Fed by the same transport-bound scope, so it retires with the transport generation. */
    val contextTokenReadings: ContextTokenReadings = transportBound.contextTokenReadings

    val closeables: List<AutoCloseable> = listOf(
        AutoCloseable {
            transportBound.subagentRepository.close()
            transportBoundJob.cancel()
        },
    )

    val agentRepository: IAgentRepository = irohAgentRepository
        ?: AppServerAgentRepository(appServerTransport(binding.platform, appServerClient))
    val blockRepository: IAgentBlockRepository? = when {
        irohMode -> admin.blockRepository
        appServerClient != null -> AppServerAgentBlockRepository(appServerTransport(binding.platform, appServerClient))
        else -> null
    }
    val scheduleRepository: IScheduleRepository =
        if (irohMode) IrohScheduleRepository(binding.irohAgentDirectoryProvider) else ScheduleRepository()

    /** The repositories this host binds itself; the transport-bound ones come from [transportBound]. */
    fun hostRepositories(): HostSessionRepositories = HostSessionRepositories(
        agentRepository = agentRepository,
        conversationRepository = UnservedConversationRepository(),
        admin = HostAdminRepositories(
            toolRepository = admin.toolRepository,
            blockRepository = blockRepository,
            mcpServerRepository = admin.mcpServerRepository,
            modelRepository = admin.modelRepository,
            projectRepository = admin.projectRepository,
            providerRepository = admin.providerRepository,
            runRepository = admin.runRepository,
        ),
        scheduleRepository = scheduleRepository,
        stepRepository = StepRepository(),
    )
}

/** The backend kind a host session serves; a remote host with no address is no backend at all. */
internal fun hostServedKind(config: LettaConfig?): BackendKind? =
    config.routedBackendKind().takeUnless { config == null || it == BackendKind.DIRECT_WS && config.serverUrl.isBlank() }

/**
 * The App Server repository transport over [client]; with no client (no App Server for this
 * session) every read fails as the unserved [SessionRoute.AGENTS] route.
 */
@OptIn(ExperimentalUuidApi::class)
private fun appServerTransport(platform: SessionPlatform, client: (suspend () -> AppServerClient)?) =
    DefaultAppServerLocalRepositoryTransport(
        clientProvider = client ?: { throw AppServerRouteUnavailable(SessionRoute.AGENTS, "IAgentRepository") },
        requestId = { operation -> "${platform.name.lowercase()}-local-$operation-${Uuid.random()}" },
    )
