package ca.oculair.baken.web.data

import ca.oculair.baken.data.backend.SessionPlatform
import ca.oculair.baken.data.canvas.CanvasRelayDial
import ca.oculair.baken.data.chat.conversations.TimelineConversationChat
import ca.oculair.baken.data.chat.runtime.ChatGateway
import ca.oculair.baken.data.context.limit.AgentContextRoutes
import ca.oculair.baken.data.memory.memfs.AppServerMemfsSource
import ca.oculair.baken.data.memory.memfs.MemfsSource
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.model.RecentModelsStore
import ca.oculair.baken.data.model.SettingsStoreRecentModels
import ca.oculair.baken.data.model.isIrohBackendUrl
import ca.oculair.baken.data.repository.agentOfTask
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcChatGateway
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ModelControlSession
import ca.oculair.baken.data.runtime.persistentIrohApprovalControls
import ca.oculair.baken.data.runtime.PermissionModeSettings
import ca.oculair.baken.data.session.graph.HostSessionBinding
import ca.oculair.baken.data.session.graph.HostSessionGraphFactory
import ca.oculair.baken.data.session.graph.HostSessionGraphProvider
import ca.oculair.baken.data.session.graph.SharedSessionRepositoryGraph
import ca.oculair.baken.data.session.graph.unservedBrowserSessionStatus
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.subagents.SubagentView
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.controller.AppServerApprovalAnswer
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.controller.AppServerRunControls
import ca.oculair.baken.data.transport.appserver.AppServerTimelineConnection
import ca.oculair.baken.data.transport.appserver.AppServerTimelineTransport
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.ui.chat.session.SubagentTimelineRoute
import ca.oculair.baken.ui.chat.session.TimelineChatRunControls
import ca.oculair.baken.ui.chat.session.TimelineChatTarget
import ca.oculair.baken.ui.chat.session.TimelineChipSources
import ca.oculair.baken.ui.chat.session.timelineModelSource
import ca.oculair.baken.web.chat.WebChatBinding
import ca.oculair.baken.web.clientstore.WebHostAppearance
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlin.random.Random

class WasmAppServerClientGateway(
    private val scope: CoroutineScope,
    /** The browser's settings store: the permission-mode choices and the approval outbox live there. */
    private val settings: SecureSettingsStore,
) {
    /**
     * letta-mobile-ckmub.17.25: the composer's mode choices and the Settings default mode, kept in the
     * browser's storage so a reload keeps them, over ws:// and Iroh alike.
     */
    val permissionModeSettings: PermissionModeSettings = PermissionModeSettings(settings)

    private val httpClient = HttpClient(Js) { install(WebSockets) }
    private val mutableState = MutableStateFlow<BackendConnectionStatus>(BackendConnectionStatus.Unconfigured)
    private val liveSession = MutableStateFlow<WasmAppServerSession?>(null)
    private var activeSession: WasmAppServerSession?
        get() = liveSession.value
        set(value) {
            liveSession.value = value
        }
    private var nextBinding: HostSessionBinding? = null
    private var connectionMonitor: Job? = null
    private val requestSessionId = Random.nextLong().toString()
    private var requestSequence = 0

    val state: StateFlow<BackendConnectionStatus> = mutableState.asStateFlow()

    /**
     * letta-mobile-ckmub.17.1 / ckmub.17.5: the live session's repository graph, built by the shared
     * factory and provider desktop uses. With no connection it is the graph of no backend (every route
     * unserved), which the shared pages bind the same way.
     */
    val sessionGraphProvider: HostSessionGraphProvider = HostSessionGraphProvider(
        HostSessionGraphFactory { nextBinding ?: disconnectedWebBinding() },
        SessionPlatform.WEB,
    )

    private val liveTransport = { activeSession?.let { sessionGraphProvider.current.channelTransport } }
    internal val hostAppearance = WebHostAppearance(sessionGraphProvider, settings, scope)

    /** The live session's `admin_rpc`. */
    val adminRpc: AdminRpcInvoker = AdminRpcInvoker.overTransport(liveTransport)

    /** What the connected host advertised; empty while none is. */
    fun hostCapabilities(): Set<String> = liveTransport()?.hostCapabilities.orEmpty()

    /** The provider and model catalog over the live session's `admin_rpc`, as desktop's Providers reads them; recents in the browser. */
    var modelControl: ModelControlSession = newModelControl()
        private set

    private fun newModelControl() = ca.oculair.baken.data.repository.modelcontrol.modelControlSession(
        liveTransport, recents = RecentModelsStore(SettingsStoreRecentModels(settings)),
    )

    /**
     * The context card's compaction and context limit, over the live session's `admin_rpc` and,
     * where a ws:// App Server does not serve them there, its own commands. An Iroh host takes no
     * native commands on its control channel, so there `admin_rpc` is the only route.
     */
    val contextRoutes: AgentContextRoutes = AgentContextRoutes(adminRpc) { activeSession?.takeIf { it.irohChat == null }?.client }

    /** letta-mobile-ckmub.17.5: the agent's MemFS files over the live session, with its `memory_updated` pushes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val memfs: MemfsSource = AppServerMemfsSource(
        client = { activeSession?.client ?: error("Connect to an App Server first") },
        events = liveSession.flatMapLatest { session -> session?.client?.events ?: emptyFlow() },
        requestId = ::nextRequestId,
    )

    private val mutableCanvasRelay = MutableStateFlow<CanvasRelayDial?>(null)

    /**
     * letta-mobile-ckmub.17.9: the way to the live session's canvas relay, once it has authenticated
     * (the host admits the relay only for an authenticated peer); null while there is none. The
     * shared [ca.oculair.baken.data.canvas.CanvasRelayAttachment] follows it.
     */
    val canvasRelay: StateFlow<CanvasRelayDial?> = mutableCanvasRelay.asStateFlow()

    suspend fun listAgents(config: LettaConfig): List<Agent> {
        unservedBrowserSessionStatus(config)?.let { status ->
            close()
            mutableState.value = status
            return emptyList()
        }

        mutableState.value = BackendConnectionStatus.Connecting
        return try {
            close()
            val session = connectWasmAppServerSession(config, scope, httpClient, permissionModeSettings.modes, ::nextRequestId)
            activeSession = session
            val auth = bounded(REQUEST_TIMEOUT_MS, "App Server authentication timed out") {
                session.client.auth(
                    AppServerCommand.Auth(
                        requestId = nextRequestId("auth"),
                        token = config.accessToken.orEmpty(),
                        capabilities = authCapabilitiesFor(config.serverUrl),
                    ),
                )
            }
            check(auth.success) { auth.error ?: "App Server authentication failed" }

            val graph = openGraph(config, session, auth.capabilities.orEmpty().toSet())
            if (isIrohBackendUrl(config.serverUrl)) {
                session.bindIrohChat(irohChatGateway())
            } else {
                val admin = session.appServerAdmin
                session.bindConversations(
                    SessionChatGateway(
                        admin, timelineTransport(session) { admin.getConversation(it).agentId },
                        graph.channelTransport, session.client,
                        graph.subagentRepository::agentOfTask,
                    ),
                )
            }
            bounded(REQUEST_TIMEOUT_MS, "Agent list timed out") { graph.agentRepository.refreshAgents() }
            mutableState.value = BackendConnectionStatus.Connected(session.label)
            mutableCanvasRelay.value = session.canvasRelay
            monitor(session)
            graph.agentRepository.agents.value
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } catch (error: Throwable) {
            close()
            mutableState.value = BackendConnectionStatus.Failed(error.displayMessage("Connection failed"))
            throw error
        }
    }

    suspend fun close() {
        val session = activeSession
        activeSession = null
        mutableCanvasRelay.value = null
        connectionMonitor?.cancel()
        connectionMonitor = null
        closeGraph()
        session?.close()
    }

    /** The shared conversation owner's gateway: the Iroh host's chat gateway itself, or over ws:// the App Server's own commands. */
    fun chatGateway(): ChatGateway? = activeSession?.conversations

    /** letta-mobile-o4ygk.4.5: [target]'s chat on the live session (timeline, run controls, chips); null with none. */
    fun chatBinding(target: TimelineChatTarget, agentModel: String?, conversations: TimelineConversationChat?): WebChatBinding? {
        val session = activeSession ?: return null
        return WebChatBinding(
            target = target,
            onHistorySettled = session.graphClient.begin(),
            slashCommands = { sessionGraphProvider.current.takeIf { activeSession === session }?.slashCommands?.let { api ->
                api to AppServerRuntimeScope(target.agentId, target.conversationId)
            } },
            transport = timelineTransport(session) { AgentId(target.agentId) },
            controls = webRunControls(AppServerRunControls(session.engine), session.irohChat, target),
            hostApprovals = session.irohChat,
            conversations = conversations,
            chips = TimelineChipSources(
                models = timelineModelSource(session.irohChat, session.appServerAdmin, agentModel, modelControl),
                permissionModes = session.permissionModes,
            ),
        )
    }

    /**
     * The shared Iroh chat gateway over the live session's channel, as desktop binds it: its models
     * (`model.list` / `model.update`), and through the shared [ca.oculair.baken.data.runtime.IrohApprovalControls] the host's parked
     * approvals (`pending_approvals`, replayed when the chat hydrates), `approval.submit` answers
     * through the durable outbox, and the mode chip over `permission_mode.get/set`.
     */
    private fun irohChatGateway(): IrohAdminRpcChatGateway {
        val channel = sessionGraphProvider.current.channelTransport
        return IrohAdminRpcChatGateway(
            channel,
            deviceLabel = WEB_BACKEND_ID,
            approvalControls = persistentIrohApprovalControls(scope, channel, permissionModeSettings, settings),
        )
    }
    /**
     * letta-mobile-zxk2n.8: where a subagent's conversation is read for the chat's dual view, over the
     * live session's socket; null while no App Server is connected or the view has no conversation.
     */
    fun subagentTimeline(view: SubagentView): SubagentTimelineRoute? {
        val session = activeSession ?: return null
        return view.conversationId?.let { SubagentTimelineRoute(timelineTransport(session) { view.agentId }, it) }
    }

    /** A conversation's timeline over [session]'s socket; [agentIdFor] names the agent a send goes to. */
    private fun timelineTransport(session: WasmAppServerSession, agentIdFor: suspend (ConversationId) -> AgentId) =
        AppServerTimelineTransport(
            AppServerTimelineConnection(
                turnEngine = session.engine,
                events = session.client.events,
                isConnected = session.isConnected,
                admin = { method, params -> session.admin(method.value, params, ::nextRequestId) },
                agentIdFor = agentIdFor,
                backendId = BackendId(WEB_BACKEND_ID),
            ),
        )

    private fun monitor(session: WasmAppServerSession) {
        connectionMonitor?.cancel()
        connectionMonitor = scope.launch {
            session.isConnected.first { connected -> !connected }
            if (activeSession === session) {
                activeSession = null
                mutableCanvasRelay.value = null
                closeGraph()
                session.onTransportDisconnected()
                val reason = session.failureReason()
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::cleanBrowserErrorMessage)
                    ?: "Connection closed"
                mutableState.value = BackendConnectionStatus.Failed(reason)
            }
        }
    }

    /** The shared session graph over [session], replacing the previous connection's. */
    private fun openGraph(
        config: LettaConfig,
        session: WasmAppServerSession,
        hostCapabilities: Set<String>,
    ): SharedSessionRepositoryGraph {
        modelControl = newModelControl()
        nextBinding = webSessionBinding(config, session.graphClient, scope, hostCapabilities)
        return sessionGraphProvider.rebuild()
    }

    /** Back to the graph of no backend; the previous generation closes. */
    private fun closeGraph() {
        if (nextBinding == null) return
        nextBinding = null
        sessionGraphProvider.rebuild()
    }

    private fun nextRequestId(prefix: String): String {
        requestSequence += 1
        return webRequestId(requestSessionId, prefix, requestSequence)
    }

    private companion object {
        const val WEB_BACKEND_ID = "web-app-server"
    }
}

/**
 * The page's stop and approval answers, scoped to [target]'s conversation. Over an Iroh host the
 * answer goes to the host that parked the request ([iroh]'s `approval.submit`); over ws:// to this
 * session's turn engine.
 */
private fun webRunControls(
    controls: AppServerRunControls,
    iroh: IrohAdminRpcChatGateway?,
    target: TimelineChatTarget,
) = TimelineChatRunControls(
    stopRun = { controls.stop(AgentId(target.agentId), ConversationId(target.conversationId)) },
    answerApproval = { answer ->
        val toolCallId = answer.toolCallIds.firstOrNull()
        if (iroh != null) {
            iroh.submitApproval(target.agentId, target.conversationId, answer.requestId, toolCallId, answer.approve, answer.reason)
        } else {
            controls.answer(
                AppServerApprovalAnswer(
                    agentId = target.agentId,
                    conversationId = target.conversationId,
                    requestId = answer.requestId,
                    toolCallId = toolCallId,
                    approve = answer.approve,
                    reason = answer.reason,
                ),
            )
        }
    },
)

internal fun webRequestId(sessionId: String, prefix: String, sequence: Int): String =
    "web-$sessionId-$prefix-$sequence"
