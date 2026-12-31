package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.controller.SyncBudgetPolicy
import ca.oculair.baken.data.controller.fanout.AppServerRuntimeEventRouter
import ca.oculair.baken.data.controller.fanout.StreamIntegrityBinding
import ca.oculair.baken.data.controller.node.iroh.EphemeralIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerConnectionState
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import ca.oculair.baken.util.Telemetry
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.Connection
import computer.iroh.Incoming
import computer.iroh.RelayMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import ca.oculair.baken.data.runtime.AgentDefaultsRepository
import ca.oculair.baken.data.runtime.StoredAgentDefaults
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Encapsulates dialing, authentication, capabilities exchange, and resource wiring for Iroh connections.
 */
internal class IrohDialer(
    private val scope: CoroutineScope,
    private val secretKeyStore: IrohSecretKeyStore = EphemeralIrohSecretKeyStore(),
    private val onConnectionLost: (reason: String, handle: IrohConnectionHandle?) -> Unit,
    engineFactory: (CoroutineScope) -> IrohTransportEngine = { IrohTransportEngine(it, externalToolRegistry = null) },
    // Create a fresh handler for each session; its peer policy is independent of App Server auth.
    private val notebookHandlerFactory: ((Endpoint, CoroutineScope) -> IrohNodeProtocolHandler?)? = null,
    private val bindEndpoint: suspend (ByteArray, List<ByteArray>) -> Endpoint = { secretKey, alpns ->
        Endpoint.bind(EndpointOptions(relayMode = RelayMode.defaultMode(), secretKey = secretKey, alpns = alpns))
    },
    /** When cadence syncs may run on this device; recovery syncs always may. */
    private val syncBudget: SyncBudgetPolicy = SyncBudgetPolicy.Unlimited,
    private val remoteSessions: RemoteNodeSessionOpener? = null,
    private val onSessionDenied: suspend (IrohConnectionHandle) -> Unit = { onConnectionLost("auth_failed", it) },
) {
    private val endpointMutex = Mutex()

    /** One engine and router for every dial of this transport, built on the first. */
    private val transportEngine by lazy { engineFactory(scope) }
    private var hostEndpoint: BoundEndpoint? = null
    private var hostNotebook: InboundNotebook? = null

    /** Bind once for the host lifetime, independently of App Server readiness. */
    suspend fun startNotebook(): Endpoint? = notebookEndpoint()?.endpoint

    private suspend fun notebookEndpoint(): BoundEndpoint? {
        if (notebookHandlerFactory == null) return null
        return endpointMutex.withLock {
            hostEndpoint?.let { return@withLock it }
            check(scope.isActive) { "Iroh host scope is closed" }
            val endpoint = bindLocalEndpoint(secretKeyStore.loadOrCreate())
            var notebook: InboundNotebook? = null
            try {
                val bound = endpoint.snapshotIdentity()
                val notebookScope = scope + SupervisorJob(scope.coroutineContext[Job])
                try {
                    notebook = notebookHandlerFactory.invoke(endpoint, notebookScope)?.let { handler ->
                        try {
                            require(handler.alpn.contentEquals(AUTOMERGE_REPO_ALPN)) { "Unexpected notebook ALPN" }
                            InboundNotebook(endpoint, handler, notebookScope).also { it.start() }
                        } catch (error: Throwable) {
                            (handler as? AutoCloseable)?.close()
                            throw error
                        }
                    }
                } finally {
                    if (notebook == null) notebookScope.coroutineContext[Job]?.cancel()
                }
                check(scope.isActive) { "Iroh host scope is closed" }
                hostNotebook = notebook
                hostEndpoint = bound
                scope.coroutineContext[Job]?.invokeOnCompletion {
                    notebook?.close()
                    runCatching { runBlocking { endpoint.shutdown() } }
                    runCatching { endpoint.close() }
                }
                bound
            } catch (error: Throwable) {
                notebook?.close()
                endpoint.shutdown()
                endpoint.close()
                throw error
            }
        }
    }

    suspend fun dial(
        config: IrohConnectConfig,
        effectiveUrlOverride: String? = null,
        onConnecting: () -> Unit = {},
    ): IrohConnectionHandle {
        val ticket = extractTicket(config, effectiveUrlOverride)
        onConnecting()
        val sharedEndpoint = notebookEndpoint()
        val localEndpoint = sharedEndpoint?.endpoint ?: bindLocalEndpoint(secretKeyStore.loadOrCreate())
        val ownedEndpoint = localEndpoint.takeIf { sharedEndpoint == null }
        var transport: IrohAppServerTransport? = null
        try {
            remoteSessions?.let { opener ->
                val bound = sharedEndpoint ?: localEndpoint.snapshotIdentity()
                val dial = opener.open(localEndpoint, ticket, config, scope)
                return attachSession(dial, config, ticket, bound, ownedEndpoint)
            }
            val dialedHandle = AtomicReference<IrohConnectionHandle?>(null)
            val irohTransport = createTransport(localEndpoint, ticket, dialedHandle)
            transport = irohTransport
            val appServerClient = DefaultAppServerClient(irohTransport)
            val serverCapabilities = authenticateClient(appServerClient, config.token)
            irohTransport.awaitConnectionReady()
            return attachDial(
                IrohDialAttachment(config, ticket, appServerClient, serverCapabilities, irohTransport),
                openConnection = { alpn -> localEndpoint.connect(IrohAppServerTransportAdapter.parseIrohAddress(ticket), alpn) },
                closeResources = { reason -> closeIrohResources(reason, irohTransport, ownedEndpoint) },
            ).also { dialedHandle.set(it) }
        } catch (error: Throwable) {
            withContext(NonCancellable) { closeIrohResources("dial_failed", transport, ownedEndpoint) }
            throw error
        }
    }

    /**
     * Binds an authenticated dial's [IrohDialAttachment.clientFor] to the transport's engine and
     * resumes an interrupted session on it. Closing the returned handle
     * interrupts the session again and then releases the dial's resources; turns end only when the
     * transport ends the session ([endSessionTurns]). Tests attach scripted clients here.
     */
    internal suspend fun attachDial(
        attachment: IrohDialAttachment,
        openConnection: (suspend (alpn: ByteArray) -> Connection)? = null,
        closeResources: suspend (reason: String) -> Unit = {},
    ): IrohConnectionHandle {
        val client = attachment.clientFor(transportEngine.agentDefaults)
        val engine = transportEngine.engine(attachment.config.clientVersion)
        val bound = transportEngine.startDial(client) { router ->
            // letta-mobile-by4vm.50: per dial, since event_seq is the dial's.
            bindIrohStreamIntegrity(router, client, scope)
        }
        try {
            transportEngine.resumeSession()
        } catch (error: Throwable) {
            withContext(NonCancellable) { transportEngine.endDial(bound, "resume_failed") }
            throw error
        }
        return IrohConnectionHandle(
            config = attachment.config,
            ticket = attachment.ticket,
            sessionId = attachment.ticket.hashCode().toString(),
            transport = attachment.transport,
            turnEngine = engine,
            serverCapabilities = attachment.serverCapabilities,
            openConnection = openConnection,
            close = { reason ->
                try {
                    transportEngine.endDial(bound, reason)
                } finally {
                    withContext(NonCancellable) { closeResources(reason) }
                }
            },
        )
    }

    /**
     * Attaches a direct [dial] (WebSocket or an already-open Iroh node session) to this engine.
     * Iroh handles use the bare ticket or address for host identity lookup, as on the normal dial path.
     */
    suspend fun attachDirect(dial: DirectAppServerDial, config: IrohConnectConfig): IrohConnectionHandle {
        val ticket = try {
            if (IrohChannelTransport.isIrohUrl(config.baseShimUrl)) extractTicket(config, null) else config.baseShimUrl
        } catch (failure: IllegalStateException) {
            withContext(NonCancellable) { dial.close("invalid_direct_iroh_address") }
            throw failure
        }
        return attachSession(dial, config, ticket, bound = null, ownedEndpoint = null)
    }

    private suspend fun attachSession(
        dial: DirectAppServerDial,
        config: IrohConnectConfig,
        ticket: String,
        bound: BoundEndpoint?,
        ownedEndpoint: Endpoint?,
    ): IrohConnectionHandle {
        val endpoint = bound?.endpoint
        var lossWatch: Job? = null
        val attached = runCatching {
            val ended = dial.connectionState.value as? AppServerConnectionState.Failed
            if (endpoint != null && ended != null) {
                if (ended.terminal) throw IrohAuthFailure("Node authentication refused")
                error("Node session ended before attachment")
            }
            attachDial(
                IrohDialAttachment(config, ticket, dial.client, dial.advertisedHostCapabilities),
                openConnection = endpoint?.let { local ->
                    { alpn -> local.connect(IrohAppServerTransportAdapter.parseIrohAddress(ticket), alpn) }
                },
                closeResources = { reason ->
                    lossWatch?.cancel()
                    try {
                        dial.close(reason)
                    } finally {
                        if (ownedEndpoint != null) closeIrohResources(reason, null, ownedEndpoint)
                    }
                },
            )
        }.onFailure { withContext(NonCancellable) { dial.close("attach_failed") } }.getOrThrow()
        val handle = attached.copy(
            adminRpcCall = dial.adminRpc,
            observerStreamFrames = dial.streamFrames,
            connectionAlive = { dial.connectionState.value.isReady },
            adminRpcStreamCall = dial.adminRpcStream,
            close = { reason ->
                dial.pairedIdentity?.value = null
                attached.close(reason)
            },
        )
        if (bound != null && config.token.isBlank()) {
            handle.pairedEndpoint = dial.pairedIdentity?.let { bound to it }
        }
        lossWatch = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val ended = dial.connectionState.first { it is AppServerConnectionState.Failed } as AppServerConnectionState.Failed
            dial.pairedIdentity?.value = null
            if (endpoint != null && ended.terminal) {
                onSessionDenied(handle)
            } else {
                onConnectionLost("app_server_socket_closed: ${ended.reason.orEmpty()}", handle)
            }
        }
        return handle
    }

    /** The session ended for good (config change, disconnect, auth failure). */
    fun endSessionTurns() {
        transportEngine.endTurns()
    }

    private fun extractTicket(config: IrohConnectConfig, effectiveUrlOverride: String?): String {
        val effectiveUrl = effectiveUrlOverride?.takeIf { it.isNotBlank() } ?: config.baseShimUrl
        if (!IrohChannelTransport.isIrohUrl(effectiveUrl)) {
            error("IrohChannelTransport requires backend URL iroh://<EndpointTicket>.")
        }
        return IrohChannelTransport.normalizeIrohAddress(effectiveUrl).takeIf { it.isNotBlank() }
            ?: error("IrohChannelTransport requires backend URL iroh://<EndpointTicket>.")
    }

    private suspend fun bindLocalEndpoint(secretKey: ByteArray): Endpoint = runCatching {
        bindEndpoint(secretKey, if (notebookHandlerFactory == null) emptyList() else listOf(AUTOMERGE_REPO_ALPN))
    }.onFailure { t ->
        Telemetry.event("IrohTransport", "bind.failed", "error" attr (t.message ?: t.toString()), "class" attr t::class.simpleName)
    }.getOrThrow()

    private fun createTransport(
        localEndpoint: Endpoint,
        ticket: String,
        dialedHandle: AtomicReference<IrohConnectionHandle?>,
    ): IrohAppServerTransport {
        return IrohAppServerTransportAdapter(
            endpoint = localEndpoint,
            onConnectionLost = { reason -> onConnectionLost(reason, dialedHandle.get()) },
        ).createTransport(
            endpoint = AppServerEndpoint(scheme = "iroh", address = ticket),
            scope = scope,
        ) as IrohAppServerTransport
    }

    private suspend fun authenticateClient(
        appServerClient: DefaultAppServerClient,
        token: String,
    ): Set<String>? {
        val auth = appServerClient.auth(
            AppServerCommand.Auth(
                requestId = "auth-${UUID.randomUUID()}",
                token = token,
                capabilities = listOf(
                    IrohFrameCodec.FRAME_PART_CAPABILITY,
                    IrohFrameCodec.GZIP_CAPABILITY,
                    ca.oculair.baken.data.transport.ServerFrame.ConversationActivity.CAPABILITY,
                ),
            ),
        )
        // letta-mobile-dpv7m.2: a denied auth is terminal even without a token. A
        // paired device sends a blank token and authenticates by NodeId; if the
        // host says no (never paired, or revoked) the session must surface
        // AuthFailed instead of carrying on "connected" into per-call denials.
        if (!auth.success) {
            throw IrohAuthFailure(auth.error ?: "Iroh auth failed")
        }
        Telemetry.event(
            "IrohTransport", "auth.negotiated",
            "success" attr auth.success,
            "serverCapabilities" attr (auth.capabilities ?: emptyList()).sorted().joinToString(","),
        )
        return auth.capabilities?.toSet()
    }

    internal class InboundNotebook(
        private val endpoint: Endpoint,
        private val handler: IrohNodeProtocolHandler,
        private val parentScope: CoroutineScope,
    ) : AutoCloseable {
        private val connections = ConcurrentHashMap.newKeySet<Connection>()
        private var acceptJob: Job? = null
        private val servingJobs = ConcurrentHashMap.newKeySet<Job>()
        @Volatile private var closed = false

        fun start() {
            check(acceptJob == null && !closed)
            acceptJob = parentScope.launch {
                acceptLoop()
            }
        }

        private suspend fun CoroutineScope.acceptLoop() {
            while (isActive) {
                acceptNextConnection()
            }
        }

        private suspend fun CoroutineScope.acceptNextConnection() {
            try {
                val incoming = endpoint.acceptNext()
                if (incoming == null) {
                    delay(100)
                    return
                }
                launch { serve(incoming) }.also { child ->
                    servingJobs.add(child)
                    child.invokeOnCompletion { servingJobs.remove(child) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive) return
                Telemetry.event("IrohTransport", "notebook.accept.failed", "error" attr (e.message ?: e.toString()))
                delay(100)
            }
        }

        private suspend fun serve(incoming: Incoming) {
            var connection: Connection? = null
            try {
                connection = establishConnection(incoming) ?: return
                val remoteId = IrohDiagnostics.endpointIdHex(connection.remoteId())
                if (!isAuthorizedPeer(connection, remoteId)) return
                connections.add(connection)
                if (!closed) handler.accept(connection, TransportPeerId(remoteId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Telemetry.event("IrohTransport", "notebook.incoming.failed", "error" attr (e.message ?: e.toString()))
            } finally {
                connection?.let {
                    connections.remove(it)
                    runCatching { it.close(0L, "closed".encodeToByteArray()) }
                }
            }
        }

        private suspend fun establishConnection(incoming: Incoming): Connection? {
            val accepting = incoming.accept()
            if (!accepting.alpn().contentEquals(AUTOMERGE_REPO_ALPN)) return null
            return withTimeout(15_000) { accepting.connect() }
        }

        private fun isAuthorizedPeer(connection: Connection, remoteId: String): Boolean {
            if (closed || !handler.authorize(TransportPeerId(remoteId))) {
                connection.close(4403L, "peer_not_allowed".encodeToByteArray())
                return false
            }
            return true
        }

        override fun close() {
            if (closed) return
            closed = true
            acceptJob?.cancel()
            servingJobs.forEach { it.cancel() }
            connections.forEach { runCatching { it.close(0L, "closed".encodeToByteArray()) } }
            connections.clear()
            parentScope.coroutineContext[Job]?.cancel()
            (handler as? AutoCloseable)?.close()
        }
    }

    /**
     * Gap detection and with it the busy/idle sync cadence, within
     * [syncBudget]. The host draws `event_seq` in wire order (it always advertises
     * [ca.oculair.baken.data.controller.fanout.StreamIntegrityMonitor.EVENT_SEQ_ORDERED_CAPABILITY]),
     * so a jump is a lost frame.
     */
    internal fun bindIrohStreamIntegrity(
        router: AppServerRuntimeEventRouter,
        client: AppServerClient,
        scope: CoroutineScope,
    ): Job = StreamIntegrityBinding(client, { "iroh-sync-${UUID.randomUUID()}" }, syncBudget)
        .bindAndStart(router, detectGaps = true, scope = scope)

    private suspend fun closeIrohResources(reason: String, transport: IrohAppServerTransport?, endpoint: Endpoint?) {
        Telemetry.event("IrohTrace", "transport.close.resources", "reason" attr reason)
        runCatching { transport?.close() }
        runCatching { endpoint?.shutdown() }
        runCatching { endpoint?.close() }
    }
}

/** An authenticated dial to attach to the transport's engine: [transport] is null for scripted test dials. */
internal class IrohDialAttachment(
    val config: IrohConnectConfig,
    val ticket: String,
    private val client: AppServerClient,
    val serverCapabilities: Set<String>?,
    val transport: IrohAppServerTransport? = null,
) : AppServerClient by client {
    /** A redial can switch the target while get_cwd_map is suspended. Check the actual dial on the send side. */
    fun clientFor(defaults: AgentDefaultsRepository?): AppServerClient =
        if (defaults == null || (defaults as? StoredAgentDefaults)?.matchesDial(ticket) == true) client else this

    /** Only a dial that cannot use the configured host's defaults goes through this wrapper. */
    override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) =
        client.runtimeStart(if (command.cwd == null) command else command.copy(cwd = null))
}

internal typealias BoundEndpoint = Pair<Endpoint, TransportPeerId>

internal val BoundEndpoint.endpoint get() = first
internal val BoundEndpoint.signer get() = second

/** A retained route may outlive the native endpoint. Capture identity before publishing it. */
internal fun Endpoint.snapshotIdentity(): BoundEndpoint = this to TransportPeerId(IrohDiagnostics.endpointIdHex(id()))
