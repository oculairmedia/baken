package ca.oculair.baken.data.node

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.node.iroh.NativeAdmin
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.node.control.CatalogLineageRoutes
import ca.oculair.baken.data.node.control.NodeControlMethods
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import kotlinx.serialization.json.JsonPrimitive
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRegistry
import ca.oculair.baken.data.controller.node.iroh.AgentChangeNotifier
import ca.oculair.baken.data.controller.node.iroh.ControllerSubagentRegistrySource
import ca.oculair.baken.data.controller.node.iroh.ConversationChangeNotifier
import ca.oculair.baken.data.controller.node.iroh.FileTurnIdentityStore
import ca.oculair.baken.data.controller.node.iroh.IrohEndpointBinding
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.LateBoundConversationRows
import ca.oculair.baken.data.controller.node.iroh.PendingApprovalsPublisher
import ca.oculair.baken.data.controller.node.iroh.PermissionModePublisher
import ca.oculair.baken.data.controller.node.iroh.SubagentRegistryPublisher
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.controller.node.iroh.join.HostJoinProtocol
import ca.oculair.baken.data.controller.node.iroh.join.IrohJoinDialer
import ca.oculair.baken.data.controller.node.iroh.join.JoinAdminHandlers
import ca.oculair.baken.data.controller.node.iroh.join.NearbyJoinCoordinator
import ca.oculair.baken.data.controller.node.iroh.join.NearbyJoinProtocol
import ca.oculair.baken.data.controller.node.iroh.join.NearbyJoinQueue
import ca.oculair.baken.data.controller.node.iroh.join.PendingJoins
import ca.oculair.baken.data.controller.node.iroh.feed.FeedPusher
import ca.oculair.baken.data.controller.node.iroh.LocalBackendAdminStore
import ca.oculair.baken.data.controller.node.iroh.MessagePage
import ca.oculair.baken.data.controller.node.iroh.feed.FeedRoutes
import ca.oculair.baken.data.controller.node.iroh.pins.AgentPinsPublisher
import ca.oculair.baken.data.controller.node.iroh.pins.AgentPinsRoutes
import ca.oculair.baken.data.controller.node.iroh.servicecredentials.ServiceCredentialRoutes
import ca.oculair.baken.data.controller.node.iroh.shellstate.ShellStatePublisher
import ca.oculair.baken.data.controller.node.iroh.shellstate.ShellStateRoutes
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceEndpointRoutes
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.VoiceV2Routes
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.HandoffBudget
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.VoiceLiveRoutes
import ca.oculair.baken.data.voice.backend.registry.ActiveVoiceBackend
import ca.oculair.baken.data.voice.backend.registry.VoiceBackendConfig
import ca.oculair.baken.data.node.carrier.InProcessNodeCarrier
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.carrier.NodePeerAcceptor
import ca.oculair.baken.data.node.carrier.NodePeerIdentity
import ca.oculair.baken.data.node.info.NodeFacts
import ca.oculair.baken.data.node.placement.dispatchCheck
import ca.oculair.baken.data.node.placement.refusals
import ca.oculair.baken.data.transport.iroh.IrohAgentMessageReceiver
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.runtime.TurnIdentityLedger
import ca.oculair.baken.data.runtime.host.LocalAppServerLease
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope

/**
 * One Baken node: the runtime controller over its App Server, the admin_rpc router, the durable
 * turn journal and its feed, the publishers that push shared state to connected peers, pairing, and
 * the Iroh endpoint that serves all of it. Hosts (the Linux service, the desktop) build one per
 * process and differ only in their [NodePorts] and [NodeConfig].
 *
 * The node is assembled in order, because an Iroh endpoint's protocols are fixed when it binds and
 * the admin router needs the App Server client:
 * 1. [endpoint] builds the endpoint with every protocol handler; the host then binds it.
 * 2. [connect] builds the controller over the App Server (a [LocalAppServerLease] or an endpoint).
 * 3. [installAdminRpc] builds the router and its publishers and attaches them to the endpoint.
 * 4. [start] starts the tools socket and begins accepting peers. A node that serves its own process first starts with
 *    [startLocal] instead, and [offerToPeers] later binds the endpoint and accepts peers on it.
 *
 * @property scope the node's lifetime; cancelling it stops everything the node launched.
 */
class NodeComposition(
    private val config: NodeConfig,
    private val ports: NodePorts,
    val scope: CoroutineScope,
) {
    /** Conversation rows for the turn identity ledger, bound to the App Server client once it exists. */
    val identityRows = LateBoundConversationRows()

    /** The node's stream-to-stored identity ledger, persisted under `turn-identity/` in its state directory. */
    val turnIdentity = TurnIdentityLedger(
        store = FileTurnIdentityStore.inHostState(config.hostStateDirectory),
        rows = identityRows,
        clock = System::currentTimeMillis,
    )

    /**
     * The node's durable turn journal, beside its other state so a restart keeps finished turns. The
     * endpoint's turns write to it and `feed.subscribe` reads it.
     */
    val feedJournal: FeedJournalStore by lazy {
        FeedJournalStore(config.hostStateDirectory.toPath().resolve("conversation-feed")).apply {
            val store = config.admin.localBackendDir?.let { LocalBackendAdminStore(java.io.File(it)) }
            if (store != null) settledPrefix = { key ->
                val conversation = if (key.conversationId.value == IdFormats.DEFAULT_CONVERSATION_ID) {
                    IdFormats.defaultConversationIdFor(key.agentId.value)
                } else key.conversationId.value
                if (store.conversationRecord(ConversationId(conversation), key.agentId) == null) {
                    emptyList()
                } else {
                    store.listMessagesProjected(conversation, key.agentId.value, MessagePage(80, null, null, "asc"))
                        .orEmpty().filterIsInstance<kotlinx.serialization.json.JsonObject>()
                }
            }
        }
    }

    /** The host's one live-voice backend, chosen by configuration (`BAKEN_VOICE_BACKEND`, `BAKEN_VOICE_BACKENDS`, `LETTA_VOICE_LIVE_URL`). */
    private val liveVoice = VoiceBackendConfig.from(System::getenv)
        ?.let(ActiveVoiceBackend::from)
        ?.let { VoiceLiveRoutes(it, scope, HandoffBudget.fromEnvironment()) }

    internal var runningCore: () -> CoreNodeHandle? = { null }

    /** The catalog shell this host serves shell state and pins from, when its running core writes it. */
    private val shellWriter = CatalogShellWriter { runningCore() }

    private val connector = NodeAppServerConnector(ports, config.requestTimeoutMs, scope)

    /** The node's Iroh endpoint with every protocol handler in [parts]; the host creates (binds) it. */
    fun endpoint(parts: NodeEndpointParts): IrohNodeEndpoint {
        lateinit var bound: IrohNodeEndpoint
        val hostId = { checkNotNull(JoinNodeId.parse(bound.nodeIdHex())) }
        val nearby = parts.pairingService?.takeIf { System.getenv("BAKEN_NEARBY_JOIN") == "1" }?.let { pairing ->
            val dialer = IrohJoinDialer({ address, alpn -> bound.connect(address, alpn) })
            val pending = PendingJoins(dialer, pairing, hostId, scope)
            val owner = NearbyJoinCoordinator(NearbyJoinQueue(hostId), pending, pairing, scope)
            NearbyJoinProtocol(owner, hostId)
        }
        bound = bindEndpoint(parts, nearby)
        return bound
    }

    private fun bindEndpoint(parts: NodeEndpointParts, nearby: NearbyJoinProtocol?): IrohNodeEndpoint = IrohNodeEndpoint(
        scope = scope,
        binding = IrohEndpointBinding(
            relayConfig = config.endpoint.relay,
            bindAddr = config.endpoint.bindAddr,
            secretKeyPath = config.endpoint.secretKeyPath,
        ),
        authPolicy = parts.authPolicy,
        appServerLinks = ::serveIrohCarrierLink,
        pairingService = parts.pairingService,
        canvasRelay = parts.canvasRelay,
        // A node that pairs devices may also sign browsers in, which needs the join ALPN to dial them.
        protocolHandlers = parts.protocolHandlers + listOfNotNull(
            HostJoinProtocol.takeIf { parts.pairingService != null }, nearby, liveVoice,
        ),
        turnIdentity = turnIdentity,
        turnJournal = feedJournal,
        placementRefusal = parts.placement.refusals(),
    ).also { endpoint ->
        val check = parts.placement.dispatchCheck()
        endpoint.adminRpcRouter.triggerRefusal = check
        parts.protocolHandlers.filterIsInstance<IrohAgentMessageReceiver>().forEach { it.deliveryRefusal = check }
    }

    /** The controller over the App Server this node supervises, advertising [tools] to its runtimes. */
    fun connect(lease: LocalAppServerLease, tools: ExternalToolRegistry): NodeAppServerConnection =
        connector.connectOwned(lease, tools)

    /** The controller over [appServer]; null runs the node without an App Server (Iroh-only stub mode). */
    fun connect(appServer: AppServerEndpoint?, tools: ExternalToolRegistry): NodeAppServerConnection =
        connector.connect(appServer, tools)

    /**
     * Builds the admin_rpc router with the node's host-held state routes and [extras], wires every
     * publisher to [endpoint]'s peers, and serves the router on it.
     */
    fun installAdminRpc(endpoint: IrohNodeEndpoint, connection: NodeAppServerConnection, extras: NodeAdminExtras) {
        connection.client?.let(identityRows::bind)
        val publishers = NodePublishers(scope)
        var subagentPublisher: SubagentRegistryPublisher? = null
        val router = adminRouterSpec(connection, extras, publishers) { source ->
            SubagentRegistryPublisher(scope, source).also { subagentPublisher = it }
        }.build()
        // Handlers close over the registry router before being copied onto the live endpoint.
        router.triggerRefusal = endpoint.adminRpcRouter.triggerRefusal
        extras.hostRoutes.forEach { it.register(router) }
        router.coreBinding = CoreBindingReader(runningCore, endpoint::nodeIdHex)::read
        NodeControlMethods(scope, runningCore) { id ->
            val request = AppServerCommand.AgentRetrieve(requestId = NativeAdmin.requestId(), agentId = id)
            val response = connection.client?.agentRetrieve(request)
            response?.success == true && response.agent?.get("id") == JsonPrimitive(id)
        }.install(router)
        CatalogLineageRoutes(runningCore).install(router)
        NodeWebPush(config, ports, scope, feedJournal).install(router, endpoint, connection, extras.pairingService)
        // Voice v2 (settings, wake catalog, active device) beside the v1 voice state; its device registry hears the
        // endpoint's connections end and pushes each standing change to its peer.
        VoiceV2Routes.forHost(
            config.hostStateDirectory.toPath(), scope, endpoint::pushToPeer,
            endpoint::addConnectionClosedListener, connection.client, liveVoice, extras.voiceMemoryDir,
        ).register(router)
        extras.pairingService?.let { pairing ->
            val nearby = endpoint.nearbyJoins
            JoinAdminHandlers.register(router, nearby?.pending ?: browserJoins(endpoint, pairing), nearby)
        }
        connection.client?.let(endpoint::attachToolsetStatuses)
        endpoint.attachPermissionModePublisher(publishers.permissionModes)
        endpoint.adminRpcRouter.copyHandlersFrom(router)
        subagentPublisher?.let(endpoint::attachSubagentPublisher)
        // Parked approvals (rules, blocked path, diffs) reach the viewers.
        endpoint.attachPendingApprovalsPublisher(PendingApprovalsPublisher(scope, connection.controller.pendingApprovals))
        publishers.attach(endpoint)
        // The journal's writes reach the connections viewing their conversation, as feed_delta frames; it registers itself on the journal.
        FeedPusher(scope, feedJournal, endpoint.conversationViewers(), endpoint::isConversationViewed)
        ports.log.info(
            "admin_rpc handlers registered " +
                "(methods: ${router.methodCount}, " +
                "subagent_registry_v1: ${AdminRpcRegistry.subagentMethods.all { it in router.registeredMethods }})",
        )
        ports.log.info("local_backend_store: " + (config.admin.localBackendDir ?: "UNSET (block.list/agent.context fail closed)"))
    }

    /** Browser sign-ins approved from a paired device, dialled from [endpoint]'s own identity. */
    private fun browserJoins(endpoint: IrohNodeEndpoint, pairing: IrohPairingService) = PendingJoins(
        dialer = IrohJoinDialer(endpoint::connect),
        pairing = pairing,
        hostId = { checkNotNull(JoinNodeId.parse(endpoint.nodeIdHex())) { "host endpoint has no node id" } },
        scope = scope,
    )

    /** Starts the host's tools socket over [connection]'s client, then accepts peers on [endpoint]. */
    suspend fun start(endpoint: IrohNodeEndpoint, connection: NodeAppServerConnection) {
        ports.toolsSocket.start(scope, connection.client)
        endpoint.start(connection.controller)
    }

    /**
     * Starts a node only this process reaches: the host's tools socket and [endpoint]'s turn host over [connection],
     * without binding or accepting on Iroh. The shell in this process then attaches through [inProcessCarrier]; the
     * node serves it the same router, turns and feed an Iroh peer gets.
     */
    suspend fun startLocal(endpoint: IrohNodeEndpoint, connection: NodeAppServerConnection) {
        ports.toolsSocket.start(scope, connection.client)
        endpoint.startTurnHost(connection.controller)
    }

    /**
     * Offers a node started with [startLocal] to remote peers as well: binds [endpoint], returning once it can be
     * dialled, and accepts peers on it under the endpoint's own policy, served by the turn host [startLocal] started.
     * The shell in this process keeps its link throughout.
     */
    suspend fun offerToPeers(endpoint: IrohNodeEndpoint) {
        endpoint.createWithRelayWait(bounded = true)
        endpoint.startAccepting()
    }

    /**
     * The node's end of a carrier link from anywhere but this process: each link is served as one node connection on
     * [endpoint], with the same router, auth, gates, viewers, turns and feed as an Iroh peer accepted there, and every
     * peer meets the endpoint's policy, whatever identity its link reports. Links are served once [start] has run; one
     * that arrives earlier is closed.
     */
    internal fun peerAcceptor(endpoint: IrohNodeEndpoint): NodePeerAcceptor = acceptor(endpoint, localShell = false)

    /** Like [peerAcceptor], but every link is the in-process shell's, admitted as an admin peer by construction. */
    private fun localShellAcceptor(endpoint: IrohNodeEndpoint): NodePeerAcceptor = acceptor(endpoint, localShell = true)

    private fun acceptor(endpoint: IrohNodeEndpoint, localShell: Boolean) = NodePeerAcceptor { link ->
        coroutineScope { endpoint.serveWire(NodePeerLinkWire(link, this, localShell)) }
    }

    /**
     * The carrier the shell in this process attaches to [endpoint]'s node with, at [IN_PROCESS_ADDRESS]. The shell
     * sees [node] as the node's identity: by default the endpoint's own Iroh id, so it sees the same node over either
     * carrier (the endpoint must be bound for the default).
     */
    internal fun inProcessCarrier(
        endpoint: IrohNodeEndpoint,
        node: NodePeerIdentity = NodePeerIdentity(endpoint.nodeIdHex()),
    ): InProcessNodeCarrier = InProcessNodeCarrier(IN_PROCESS_NAME, node, localShellAcceptor(endpoint), scope)

    companion object {
        private const val IN_PROCESS_NAME = "node"

        /** The address the shell dials its own process's node at over the in-process carrier. */
        internal val IN_PROCESS_ADDRESS: NodeAddress = NodeAddress(InProcessNodeCarrier.SCHEME + IN_PROCESS_NAME)
    }

    private fun adminRouterSpec(
        connection: NodeAppServerConnection,
        extras: NodeAdminExtras,
        publishers: NodePublishers,
        subagentPublisher: (ControllerSubagentRegistrySource) -> SubagentRegistryPublisher,
    ): NodeAdminRouterSpec {
        val admin = config.admin
        val stateDir = config.hostStateDirectory.toPath()
        return NodeAdminRouterSpec(
            controller = connection.controller,
            pairingService = extras.pairingService,
            nativeClient = connection.client,
            vibesyncBaseUrl = admin.vibesyncBaseUrl,
            beadsBaseUrl = admin.beadsBaseUrl,
            beadsTokenFile = admin.beadsTokenFile,
            subagentRegistryFile = admin.subagentRegistryFile,
            appServerProcessIdentity = ports.processIdentity,
            skillsDir = admin.skillsDir,
            localBackendDir = admin.localBackendDir,
            eventScope = scope,
            agentChanges = publishers.agentChanges,
            conversationChanges = publishers.conversationChanges,
            modelExposureFile = config.modelExposureFile,
            runRecordsFile = admin.runRecordsFile,
            mailboxStore = admin.mailboxStore,
            turnIdentity = turnIdentity,
            pairingQr = extras.pairingQr,
            subagentPublisher = subagentPublisher,
            permissionModes = publishers.permissionModes,
            pluginRoutes = extras.pluginRoutes,
            canvasMountRoutes = extras.canvasMountRoutes,
            // The shared speech setup lives beside the model exposure decisions, its key in an owner-only
            // file; each agent's voice core is read from its own `voice` memory block.
            voiceRoutes = VoiceEndpointRoutes.forHost(stateDir, extras.voiceMemoryDir),
            // Where this host's core writes the catalog shell (it is the genesis node), shell state and pins live
            // there (catalog-v1 §6.5); otherwise in the host's own files.
            pinsRoutes = AgentPinsRoutes.forHost(stateDir, publishers.pins, shellWriter::catalog),
            shellStateRoutes = ShellStateRoutes.forHost(stateDir, publishers.shellState, shellWriter::catalog),
            // Non-LLM service credentials live beside them too; the secrets in an owner-only file.
            serviceCredentialRoutes = ServiceCredentialRoutes.forHost(stateDir),
            feedRoutes = FeedRoutes.forHost(feedJournal, pushes = true),
            nodeFacts = NodeFacts(
                os = config.identity.os,
                appVersion = config.identity.appVersion,
                capabilities = config.identity.capabilities,
                runtimePatches = ports.runtimePatches,
            ),
        )
    }
}

/** The publishers that push the node's shared state to every connected peer. */
private class NodePublishers(scope: CoroutineScope) {
    val agentChanges = AgentChangeNotifier(scope)
    val conversationChanges = ConversationChangeNotifier(scope)

    /** A confirmed permission_mode.set reaches every viewer's chip. */
    val permissionModes = PermissionModePublisher(scope)

    /** The pinned agents every device shares. */
    val pins = AgentPinsPublisher(scope)

    /** The shell state document every device shares. */
    val shellState = ShellStatePublisher(scope)

    fun attach(endpoint: IrohNodeEndpoint) {
        agentChanges.attach(endpoint.agentChangeTarget())
        conversationChanges.attach(endpoint.conversationChangeTarget())
        pins.attach(endpoint::broadcastPinsUpdated)
        shellState.attach(endpoint::broadcastShellStateUpdated)
    }
}
