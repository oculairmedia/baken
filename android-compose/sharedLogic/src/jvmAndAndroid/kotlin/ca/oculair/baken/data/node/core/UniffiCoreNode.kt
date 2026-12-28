package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.CatalogDocument
import ca.oculair.baken.core.ffi.CatalogEvent
import ca.oculair.baken.core.ffi.CatalogEventListener
import ca.oculair.baken.core.ffi.CatalogHolding
import ca.oculair.baken.core.ffi.CoreBinding
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.CoreNode
import ca.oculair.baken.core.ffi.HeldAgentsListener
import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.core.ffi.LocalPlacementsListener
import ca.oculair.baken.core.ffi.MembershipHeadInsert
import ca.oculair.baken.core.ffi.MembershipListener
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.NodeEvent
import ca.oculair.baken.core.ffi.NodeEventListener
import ca.oculair.baken.core.ffi.NodeInfo
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.PlatformHooks
import ca.oculair.baken.core.ffi.PresenceListener
import ca.oculair.baken.core.ffi.ReplicationListener
import ca.oculair.baken.core.ffi.ReplicationStatus
import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.TaskHandle
import ca.oculair.baken.core.ffi.Transport
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.shell.CoreCatalogShell
import ca.oculair.baken.data.node.core.shell.CoreShellWrite
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/**
 * [CoreNodeHandle] over the generated bindings. The core's synchronous reads run on [blocking]
 * (never the caller's thread, which may be a UI thread); its suspend calls are awaited directly,
 * since the core runs them on the node's own runtime. Streams follow ffi-v1: the listener only
 * hands values to the flow's channel, and closing the flow cancels the core's task.
 */
class UniffiCoreNode internal constructor(
    private val node: CoreNode,
    private val blocking: CoroutineContext,
    private val bootstrap: CoreMembershipBootstrap?,
    override val startupProfiles: Map<String, String?>? = null,
) : CoreNodeHandle,
    CoreNodeMembershipControl by UniffiMembershipControl(node, blocking),
    CoreNodeAgentControl by UniffiAgentControl(node, blocking) {
    /** Bind a native node using its configured membership. */
    constructor(node: CoreNode, blocking: CoroutineContext = Dispatchers.IO) : this(node, blocking, null)

    override suspend fun start(): String = bootstrap?.start(this, node::start) ?: node.start()

    override suspend fun stop() = node.stop()

    override val isRunning: Boolean get() = node.isRunning()

    override suspend fun address(): PeerAddress = withContext(blocking) { node.address() }

    override suspend fun connect(peer: PeerAddress) = node.connect(peer)

    internal suspend fun runtimeParity(): String = withContext(blocking) { node.runtimeParity() }

    override suspend fun info(): NodeInfo = withContext(blocking) { node.info() }

    override suspend fun coreBinding(endpoint: TransportPeerId): CoreBinding =
        withContext(blocking) { node.coreBinding(endpoint.value) }

    override suspend fun catalogDocuments(): List<CatalogDocument> = node.catalogDocuments()

    override suspend fun catalogViewJson(url: String): String = node.catalogViewJson(url)

    override suspend fun catalogRecordBranch(requestJson: String): Boolean = node.catalogRecordBranch(requestJson)

    override suspend fun catalogSessionTreeJson(agent: AgentId): String? = node.catalogSessionTreeJson(agent.value)

    override val catalogShell: CoreCatalogShell = object : CoreCatalogShell {
        override suspend fun create() {
            node.catalogCreateShell()
        }

        override suspend fun stateJson(): String = node.catalogShellStateJson()

        override suspend fun pinsJson(): String = node.catalogShellPinsJson()

        override suspend fun propose(write: CoreShellWrite): String = node.catalogShellPropose(write.paramsJson, write.asker)

        override suspend fun setPins(write: CoreShellWrite): String = node.catalogShellSetPins(write.paramsJson, write.asker)
    }

    override fun catalogEvents(): Flow<CatalogEvent> = coreStream<CatalogEvent>(blocking) { channel ->
        node.subscribeCatalogEvents(
            object : CatalogEventListener {
                override fun onEvent(event: CatalogEvent) {
                    channel.trySend(event)
                }
            },
        )
    }.buffer(Channel.UNLIMITED)

    override fun nodeEvents(): Flow<NodeEvent> = coreStream<NodeEvent>(blocking) { channel ->
        node.subscribeNodeEvents(
            object : NodeEventListener {
                override fun onEvent(event: NodeEvent) {
                    channel.trySend(event)
                }
            },
        )
    }.buffer(Channel.UNLIMITED)

    /** Frees the native node; stop it first. */
    override fun close() = node.close()

    companion object {
        /** A node with these options, transport and platform implementations; nothing runs until [start]. */
        fun create(
            options: NodeOptions,
            transport: Transport,
            host: RuntimeHost,
            hooks: PlatformHooks,
        ): UniffiCoreNode = UniffiCoreNode(
            CoreNode(options, transport, host, hooks), Dispatchers.IO, null, options.startupProfiles(),
        )
    }
}

/** The membership reads, ops and view stream of one core node. */
private class UniffiMembershipControl(
    private val node: CoreNode,
    private val blocking: CoroutineContext,
) : CoreNodeMembershipControl {
    override suspend fun membership(): MembershipView = withContext(blocking) { node.membership() }

    override suspend fun addMembershipOps(envelopes: List<ByteArray>): Boolean = node.addMembershipOps(envelopes)

    override suspend fun addMembershipOpAtHead(expectedHead: String, envelope: ByteArray): MembershipHeadInsert =
        node.addMembershipOpAtHead(expectedHead, envelope)

    override suspend fun membershipOps(): List<SignedMembershipOp> = withContext(blocking) { node.membershipOps() }

    override suspend fun membershipHeads(): List<String> = withContext(blocking) { node.membershipHeads() }

    override fun membershipViews(): Flow<MembershipView> = coreStream<MembershipView>(blocking) { channel ->
        node.subscribeMembership(
            object : MembershipListener {
                override fun onView(view: MembershipView) {
                    channel.trySend(view)
                }
            },
        )
    }.conflate()

    override fun presenceViews(): Flow<List<PeerPresence>> = coreStream<List<PeerPresence>>(blocking) { channel ->
        node.subscribePresence(
            object : PresenceListener {
                override fun onPresence(peers: List<PeerPresence>) {
                    channel.trySend(peers)
                }
            },
        )
    }.conflate()

    override fun heldAgentViews(): Flow<List<CatalogHolding>> = coreStream<List<CatalogHolding>>(blocking) { channel ->
        node.subscribeHeldAgents(
            object : HeldAgentsListener {
                override fun onHeldAgents(holdings: List<CatalogHolding>) {
                    channel.trySend(holdings)
                }
            },
        )
    }.conflate()
}

/** The agent placement read, creation and move of one core node. */
private class UniffiAgentControl(private val node: CoreNode, private val blocking: CoroutineContext) : CoreNodeAgentControl {
    override suspend fun localPlacements(): List<LocalPlacement> = node.localPlacements()

    override fun localPlacementViews(): Flow<List<LocalPlacement>> = coreStream<List<LocalPlacement>>(blocking) { channel ->
        node.subscribeLocalPlacements(
            object : LocalPlacementsListener {
                override fun onLocalPlacements(placements: List<LocalPlacement>) {
                    channel.trySend(placements)
                }

                override fun onError(error: CoreException) {
                    channel.close(error)
                }

                override fun onClosed() {
                    channel.close()
                }
            },
        )
    }.conflate()

    override suspend fun placement(agent: AgentId): PlacementStatus? = node.placement(agent.value)

    override fun replication(agent: AgentId): Flow<ReplicationStatus?> = coreStream<ReplicationStatus?>(blocking) { channel ->
        node.subscribeReplication(
            agent.value,
            object : ReplicationListener {
                override fun onStatus(status: ReplicationStatus?) {
                    channel.trySend(status)
                }

                override fun onClosed() {
                    channel.close()
                }
            },
        )
    }.conflate()

    override suspend fun createAgent(agent: AgentId) = node.createAgent(agent.value)

    override suspend fun moveAgent(agent: AgentId, target: CoreNodeId) = node.moveAgent(agent.value, target.hex)

    override suspend fun requestMove(agent: AgentId, target: CoreNodeId) = node.requestMove(agent.value, target.hex)

    override suspend fun moveCheck(agent: AgentId, targets: List<CoreNodeId>) =
        node.moveCheck(agent.value, targets.map { it.hex })

    override suspend fun takeOverAgent(agent: AgentId) = node.takeOverAgent(agent.value)

    override suspend fun failoverSetting(agent: AgentId) = node.failoverSetting(agent.value)
}

/** A cold flow over one core stream: subscribes on collection, cancels the task when it ends. */
private fun <T> coreStream(blocking: CoroutineContext, subscribe: (ProducerScope<T>) -> TaskHandle): Flow<T> =
    callbackFlow {
        var handle: TaskHandle? = null
        try {
            withContext(blocking) { handle = subscribe(this@callbackFlow) }
            awaitClose {}
        } finally {
            handle?.cancel()
            handle?.close()
        }
    }

/** A snapshot of the keys passed to the core, distinguishing an empty table from an unknown one. */
internal fun NodeOptions.startupProfiles(names: Map<String, String> = emptyMap()): Map<String, String?>? =
    bindings?.modelProfiles?.associate { it.profile to names[it.profile] }
