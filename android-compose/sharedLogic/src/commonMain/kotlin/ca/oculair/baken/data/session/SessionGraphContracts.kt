package ca.oculair.baken.data.session

import ca.oculair.baken.data.transport.appserver.AppServerSlashCommandApi
import ca.oculair.baken.data.backend.SessionCapabilities
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.repository.api.IAgentBlockRepository
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.repository.api.ICronRepository
import ca.oculair.baken.data.repository.api.IMcpServerRepository
import ca.oculair.baken.data.repository.api.IModelRepository
import ca.oculair.baken.data.repository.api.IProjectRepository
import ca.oculair.baken.data.repository.api.IProviderRepository
import ca.oculair.baken.data.repository.api.IRunRepository
import ca.oculair.baken.data.repository.api.IScheduleRepository
import ca.oculair.baken.data.repository.api.ISelfTodoRepository
import ca.oculair.baken.data.repository.api.IStepRepository
import ca.oculair.baken.data.repository.api.ISubagentRepository
import ca.oculair.baken.data.repository.api.IToolRepository
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.runtime.BackendDescriptor
import ca.oculair.baken.data.transport.ChannelTransportState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import ca.oculair.baken.data.lanes.ConversationLaneProjection

/**
 * KMP-safe session graph surface for chat, timeline, and runtime wiring.
 *
 * Android-only list/paging repositories remain platform-side until a paging
 * neutral contract exists; this graph intentionally includes only contracts
 * already safe for commonMain consumers.
 *
 * Hosts obtain graphs via [SessionRepositoryGraphFactory] and hold them in a
 * [SessionRepositoryGraphProvider] — prefer [DefaultSessionRepositoryGraphProvider]
 * so Android and Desktop share rebuild / switch semantics.
 */
interface SessionRepositoryGraph {
    /** Session-owned activity/read state, independent of the view displaying it. */
    val conversationLanes: ConversationLaneProjection? get() = null
    /** Foreground owners live for this trusted backend generation, independently of subscribers. */
    val activeTurns: ca.oculair.baken.data.presence.ActiveTurnSession? get() = null
    /** Host commands built once for this transport generation. */
    val slashCommands: AppServerSlashCommandApi? get() = null
    val id: Long
    val backendDescriptor: BackendDescriptor
    val agentRepository: IAgentRepository
    val blockRepository: IAgentBlockRepository?
        get() = null
    val channelTransport: IChannelTransport
    val conversationRepository: IConversationRepository
    val cronRepository: ICronRepository
    val mcpServerRepository: IMcpServerRepository
    val modelRepository: IModelRepository
    val projectRepository: IProjectRepository
    val runRepository: IRunRepository
    val providerRepository: IProviderRepository
    val scheduleRepository: IScheduleRepository
    val selfTodoRepository: ISelfTodoRepository
    val stepRepository: IStepRepository
    val subagentRepository: ISubagentRepository
    val toolRepository: IToolRepository

    /**
     * Which optional routes this graph serves. A repository for a route it
     * does not serve throws [ca.oculair.baken.data.backend.AppServerRouteUnavailable] on every call,
     * so ask here (or use [ifSupported]) before touching one.
     */
    val capabilities: SessionCapabilities

    fun close()
}

/** [read] when this graph serves [route]; null (render "not available") when it does not. */
inline fun <T> SessionRepositoryGraph.ifSupported(route: SessionRoute, read: SessionRepositoryGraph.() -> T): T? =
    if (capabilities.supports(route)) read() else null

/** The agent roster, or an empty one (a new flow; remember it per graph) where no agents are served. */
fun SessionRepositoryGraph.agentRosterOrEmpty(): StateFlow<List<Agent>> =
    ifSupported(SessionRoute.AGENTS) { agentRepository.agents } ?: MutableStateFlow(emptyList())

/** The LLM catalog, or an empty one (a new flow; remember it per graph) where no models are served. */
fun SessionRepositoryGraph.llmModelsOrEmpty(): StateFlow<List<LlmModel>> =
    ifSupported(SessionRoute.MODELS) { modelRepository.llmModels } ?: MutableStateFlow(emptyList())

interface SessionRepositoryGraphFactory<out Graph : SessionRepositoryGraph> {
    fun create(): Graph
}

interface SessionRepositoryGraphProvider<Graph : SessionRepositoryGraph> {
    val currentGraph: StateFlow<Graph>
    /** A projection of this provider's captured owners, with no independently retained lifetime. */
    val activeTurnSessions: StateFlow<ca.oculair.baken.data.presence.ActiveTurnSession?>
        get() = ca.oculair.baken.data.flow.DerivedStateFlow(currentGraph.map { it.activeTurns }) { current.activeTurns }
    val sessionError: StateFlow<Throwable?>
    val current: Graph

    fun rebuild(): Graph

    suspend fun <T> withCurrentSession(block: suspend (Graph) -> T): T
}

/** Null while reading; successful completion includes an empty roster. */
fun SessionRepositoryGraph.homeRoster(): Flow<Result<Unit>?> = homeRoster(channelTransport.state, agentRepository::refreshAgents)

/** The first read can itself dial the server. A later handshake can recover a failed read. */
internal fun homeRoster(states: Flow<ChannelTransportState>, read: suspend () -> Unit): Flow<Result<Unit>?> = flow {
    var first = true
    states.distinctUntilChanged().collect { state ->
        if (first || state is ChannelTransportState.Connected) {
            first = false
            emit(null)
            val result = try {
                read()
                Result.success(Unit)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                Result.failure<Unit>(failure)
            }
            emit(result)
        }
    }
}
