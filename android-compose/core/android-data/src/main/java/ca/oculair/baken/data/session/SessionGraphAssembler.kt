package ca.oculair.baken.data.session

import ca.oculair.baken.data.backend.ConversationListingFactory
import ca.oculair.baken.data.backend.SessionCapabilities
import ca.oculair.baken.data.backend.SessionPlatform
import ca.oculair.baken.data.context.ContextReadingSnapshots
import ca.oculair.baken.data.session.graph.HostAdminRepositories
import ca.oculair.baken.data.session.graph.HostSessionRepositories
import ca.oculair.baken.data.session.graph.SessionGraphIdentity
import ca.oculair.baken.data.session.graph.SharedSessionGraph
import ca.oculair.baken.data.session.graph.SharedSessionRepositoryGraph
import ca.oculair.baken.data.session.graph.adminRepositories
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.local.AgentDao
import ca.oculair.baken.data.local.ConversationDao
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.AgentRepository
import ca.oculair.baken.data.repository.AllConversationsRepository
import ca.oculair.baken.data.repository.api.rosterForLists
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.ConversationRepository
import ca.oculair.baken.data.repository.ScheduleRepository
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcAgentDirectory
import ca.oculair.baken.data.repository.iroh.IrohScheduleRepository
import ca.oculair.baken.data.repository.StepRepository
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.repository.IrohAdminRpcConversationListSource
import ca.oculair.baken.data.repository.activeBackendUsesChannel
import ca.oculair.baken.data.repository.routedBackendKind
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.runtime.BackendDescriptor
import dagger.Lazy
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hilt-owned assembler that wires session-scoped repositories onto a
 * [SessionGraph]. App consumers receive the same repositories through
 * SessionScoped* Hilt bindings; this class only builds each graph generation.
 */
@Singleton
// letta-mobile-g2ff0: agentDao and conversationDao are dagger.Lazy<T> so Room init
// happens lazily on the first dao.get() (inside clearCachesForNewSession /
// repositoryScope.launch), not on the main thread during Hilt graph resolution.
class SessionGraphAssembler @Inject constructor(
    private val listingFactory: ConversationListingFactory,
    private val agentDao: Lazy<AgentDao>,
    private val conversationDao: Lazy<ConversationDao>,
    /** letta-mobile-ckmub.4: the backend seam; production binds [SessionRemoteSources.None]. */
    private val remoteSources: SessionRemoteSources = SessionRemoteSources.None,
    /** letta-mobile-wdm6i: where the context chip's last readings survive a restart. */
    private val settingsStore: SecureSettingsStore? = null,
) {
    /**
     * Deletes the previous session's cached rows over the raw DAOs. Runs in the background; the
     * new generation's repositories wait on its [SessionGraphAssembleRequest.cacheGate].
     */
    suspend fun clearCachesForNewSession() {
        agentDao.get().deleteAll()
        conversationDao.get().deleteAll()
        conversationDao.get().deleteAllRefreshStates()
    }

    fun assemble(request: SessionGraphAssembleRequest): SessionGraph {
        val agentRepository = createAgentRepository(request)
        val conversationRepos = createConversationRepos(request, agentRepository)
        val adminRepositories = createAdminRepositories(request)
        // letta-mobile-by4vm.24: the transport-bound repositories every host builds alike.
        val transportBound = SharedSessionGraph.transportBound(
            transport = request.channelTransport,
            scope = request.scope,
            snapshots = settingsStore?.let(::ContextReadingSnapshots),
        )
        // letta-mobile-by4vm.110.6: every backend's channel answers the schedule admin_rpc.
        val useIroh = request.settingsRepository?.activeBackendUsesChannel() == true
        val repositories = SharedSessionRepositoryGraph(
            identity = SessionGraphIdentity(
                id = request.graphId,
                backendDescriptor = request.backendDescriptor,
                channelTransport = request.channelTransport,
                capabilities = sessionCapabilities(request),
            ),
            host = HostSessionRepositories(
                agentRepository = agentRepository,
                conversationRepository = conversationRepos.conversation,
                admin = HostAdminRepositories(
                    toolRepository = adminRepositories.toolRepository,
                    blockRepository = adminRepositories.blockRepository,
                    mcpServerRepository = adminRepositories.mcpServerRepository,
                    modelRepository = adminRepositories.modelRepository,
                    projectRepository = adminRepositories.projectRepository,
                    providerRepository = adminRepositories.providerRepository,
                    runRepository = adminRepositories.runRepository,
                ),
                scheduleRepository = createScheduleRepository(useIroh, request.channelTransport),
                stepRepository = StepRepository(),
            ),
            transportBound = transportBound,
        )
        return SessionGraph(
            repositories = repositories,
            scope = request.scope,
            allConversationsRepository = conversationRepos.allConversations,
            capturedConfig = request.activeConfig,
        )
    }

    private fun createAgentRepository(request: SessionGraphAssembleRequest): AgentRepository =
        AgentRepository(
            remote = remoteSources.agents,
            agentDao = agentDao,
            repositoryScope = request.scope,
            settingsRepository = request.settingsRepository,
            transport = request.channelTransport,
            cacheGate = request.cacheGate,
        )

    private fun createConversationRepos(
        request: SessionGraphAssembleRequest,
        agentRepository: AgentRepository,
    ): ConversationRepos {
        val irohConversationListSource = request.irohSource(::IrohAdminRpcConversationListSource)
        return ConversationRepos(
            allConversations = AllConversationsRepository(
                listingFactory = listingFactory,
                // letta-mobile-fyo4s: the list reads each roster agent's own conversations.
                roster = { agentRepository.rosterForLists() },
                remote = remoteSources.conversations,
                conversationDao = conversationDao,
                repositoryScope = request.scope,
                irohConversationListSource = irohConversationListSource,
                // letta-mobile-lks7m: conversations started on another device arrive as pushes.
                transport = request.channelTransport,
                cacheGate = request.cacheGate,
                // letta-mobile-ybdv3: pinned agents' pages load beside the recents, as on web and desktop.
                pinnedAgents = { request.settingsRepository.pinnedAgents() },
            ),
            conversation = ConversationRepository(
                remote = remoteSources.conversations,
                agentRepository = agentRepository,
                conversationDao = conversationDao,
                repositoryScope = request.scope,
                irohConversationListSource = irohConversationListSource,
                // letta-mobile-xj85j: the in-chat picker follows other devices' changes too.
                transport = request.channelTransport,
                cacheGate = request.cacheGate,
            ),
        )
    }

    // letta-mobile-by4vm.87/.103: the admin repositories (tools and memory blocks included) desktop
    // builds too, over the same builder.
    private fun createAdminRepositories(request: SessionGraphAssembleRequest) =
        SharedSessionGraph.adminRepositories(
            transport = request.channelTransport,
            settings = request.settingsRepository,
            remotes = remoteSources.admin,
        )

    /**
     * letta-mobile-by4vm.13: what this graph serves — the Android row of the
     * [ca.oculair.baken.data.backend.SessionRouteMatrix] for the config's backend kind, plus any route
     * a bound remote source adds. The Iroh host's advertised features are read live.
     */
    private fun sessionCapabilities(request: SessionGraphAssembleRequest): SessionCapabilities =
        SessionCapabilities.forSession(
            platform = SessionPlatform.ANDROID,
            kind = request.activeConfig?.routedBackendKind(),
            hostCapabilities = { request.channelTransport.hostCapabilities },
            extraBound = remoteSources.boundRoutes(),
        )

    /** An Iroh admin_rpc source over this graph's transport, when the graph has settings to scope it. */
    private fun <T> SessionGraphAssembleRequest.irohSource(source: (IChannelTransport, ISettingsRepository) -> T): T? =
        settingsRepository?.let { source(channelTransport, it) }

    private fun createScheduleRepository(
        useIroh: Boolean,
        channelTransport: IChannelTransport,
    ) = if (useIroh) {
        val directory = IrohAdminRpcAgentDirectory(channelTransport)
        IrohScheduleRepository { directory }
    } else {
        ScheduleRepository(remoteSources.schedules)
    }

    fun remoteLettaDescriptor(config: LettaConfig?): BackendDescriptor =
        remoteLettaBackendDescriptor(config, ANDROID_REMOTE_LETTA_ID_PREFIX)

    private data class ConversationRepos(
        val allConversations: AllConversationsRepository,
        val conversation: ConversationRepository,
    )
}

/** The pinned agents as the conversation list reads them; none without settings. */
private suspend fun ISettingsRepository?.pinnedAgents(): Set<AgentId> =
    this?.getPinnedAgentIds()?.first().orEmpty().mapTo(mutableSetOf(), ::AgentId)
