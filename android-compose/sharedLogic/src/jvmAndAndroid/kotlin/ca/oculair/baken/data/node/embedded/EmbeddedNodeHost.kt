package ca.oculair.baken.data.node.embedded

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.NodeAdminExtras
import ca.oculair.baken.data.node.NodeComposition
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.NodeConfig
import ca.oculair.baken.data.node.NodeEndpointParts
import ca.oculair.baken.data.node.NodePorts
import ca.oculair.baken.data.node.carrier.InProcessNodeCarrier
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.carrier.NodeCarrier
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeLink
import ca.oculair.baken.data.node.carrier.NodePeerIdentity
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.runtime.host.LocalAppServerLease
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * What an embedded node is built from. [config], [tools] and [appServer] are read again for every generation, so a
 * changed backend directory or a restarted App Server reaches the next one.
 *
 * @property config the node's plain configuration (its state directory, admin services).
 * @property ports the host's platform ports (process identity, tools socket, log, HTTP clients).
 * @property tools the external tools the node advertises to its runtimes.
 * @property appServer leases the App Server the node supervises; null runs the node without one.
 * @property placement the Rust core's gate every turn input passes (node-protocol-v1 N-4.6a); open when the host runs
 *   no core.
 * @property peers who reaches the node besides the shell in this process. [EmbeddedNodePeers.Paired] needs
 *   [NodeConfig.endpoint]'s `secretKeyPath`: the node's own, stable identity.
 */
class EmbeddedNodeSpec(
    val config: () -> NodeConfig,
    val ports: NodePorts,
    val tools: () -> ExternalToolRegistry,
    val appServer: suspend () -> LocalAppServerLease?,
    val placement: AgentPlacementGate = AgentPlacementGate.Open,
    val peers: EmbeddedNodePeers = EmbeddedNodePeers.None,
) {
    internal var runningCore: () -> CoreNodeHandle? = { null }
    internal val turns = placement as? EmbeddedTurnBindings ?: EmbeddedTurnBindings(placement)
}

/**
 * A node that runs inside the host's own process and is reached only from it: the desktop's node. It is a
 * [NodeCarrier] for the one address [ADDRESS]; the shell dials it exactly as it dials a node over Iroh and holds no
 * reference into it, so moving the node into its own process later swaps this carrier for one that serializes.
 *
 * The node starts on the first dial and lives in generations: each generation is one [NodeComposition] over one App
 * Server lease, started in a child of [scope]. [restart] ends the current generation, which loses every link to it, so
 * attached shells redial and the next dial starts a fresh generation (a restarted App Server listens on a new port and
 * token, which a running node cannot follow).
 *
 * With [EmbeddedNodeSpec.peers] at [EmbeddedNodePeers.Paired] each generation also offers the node to the person's
 * paired devices: once it serves this process it binds its Iroh endpoint in the background (the shell never waits on
 * the network), admits paired devices and devices redeeming an invite, and shuts the endpoint down when it ends. The
 * shell here is the node's admin, so it mints the invites and revokes the devices.
 */
class EmbeddedNodeHost(
    private val spec: EmbeddedNodeSpec,
    private val scope: CoroutineScope,
) : NodeCarrier, AutoCloseable {
    private val lifecycle = Any()
    private var current: Generation? = null
    private var closed = false
    private val runningState = MutableStateFlow(false)

    /** Whether a generation is running now. */
    val running: StateFlow<Boolean> = runningState.asStateFlow()

    override suspend fun dial(address: NodeAddress): NodeLink {
        if (address != ADDRESS) throw unreachable("no embedded node at ${address.value}")
        return generation().dial(address)
    }

    /** Lose the old links and await their cleanup before a new generation may use the same stores. */
    suspend fun restart() = stopAndJoin(permanent = false)

    /** Refuse all future dials and signal cancellation without waiting on the calling thread. */
    override fun close() {
        stop(permanent = true)
    }

    /** The owner can wait for shutdown even if another caller has already closed the node. */
    internal suspend fun stopAndJoin() = stopAndJoin(permanent = true)

    private suspend fun stopAndJoin(permanent: Boolean) {
        val ending = stop(permanent) ?: return
        withContext(NonCancellable) { ending.finished.await() }
    }

    private fun stop(permanent: Boolean): Generation? {
        val ending = synchronized(lifecycle) {
            if (permanent) closed = true
            current?.stopping = true
            runningState.value = false
            current
        }
        ending?.job?.cancel()
        return ending
    }

    private suspend fun generation(): InProcessNodeCarrier {
        while (true) {
            currentCoroutineContext().ensureActive()
            val carrier = selectGeneration().awaitCarrier()
            if (carrier != null) return carrier
        }
    }

    private fun selectGeneration(): Generation = synchronized(lifecycle) {
        if (closed || !scope.isActive) throw unreachable("the embedded node has stopped")
        current ?: Generation().also {
            current = it
            it.trackCompletion()
        }
    }

    // Publish the lazy job before lease acquisition. Never hold the lock while starting, cancelling or joining it.
    private inner class Generation {
        val ready = CompletableDeferred<InProcessNodeCarrier>()
        val finished = CompletableDeferred<Unit>()
        @Volatile var stopping = false
        private var startupFailure: Throwable? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runCatching { serve() }.onFailure { failure ->
                if (failure is CancellationException || ready.isCompleted) throw failure
                startupFailure = failure
            }
        }

        // A stopping generation must release its stores before the caller selects a replacement.
        suspend fun awaitCarrier(): InProcessNodeCarrier? {
            if (stopping) {
                finished.await()
                return null
            }
            job.start()
            val carrier = ready.await()
            return if (!stopping && job.isActive) carrier else null
        }

        fun trackCompletion() {
            job.invokeOnCompletion {
                synchronized(lifecycle) {
                    if (current === this) {
                        current = null
                        runningState.value = false
                    }
                }
                if (!ready.isCompleted) {
                    ready.completeExceptionally(startupFailure ?: unreachable("the embedded node stopped during startup"))
                }
                finished.complete(Unit)
            }
        }

        private suspend fun serve() {
            val lease = spec.appServer()
            try {
                supervisorScope<Unit> {
                    ensureActive()
                    val carrier = compose(this, lease)
                    synchronized(lifecycle) {
                        ensureActive()
                        if (stopping) throw CancellationException("embedded node stopped")
                        runningState.value = true
                    }
                    ready.complete(carrier)
                    awaitCancellation()
                }
            } finally {
                // The supervised endpoint and journal writers have finished, including their cancellation cleanup.
                lease?.close()
            }
        }
    }

    private suspend fun compose(generationScope: CoroutineScope, lease: LocalAppServerLease?): InProcessNodeCarrier {
        val config = spec.config()
        val node = NodeComposition(config, spec.ports, generationScope)
        node.runningCore = spec.runningCore
        val peering = if (spec.peers == EmbeddedNodePeers.Paired) EmbeddedNodePeering.forNode(config, spec.ports.log) else null
        val endpoint = node.endpoint(peering.endpointParts(spec.turns))
        val tools = spec.tools()
        val connection = lease?.let { node.connect(it, tools) } ?: node.connect(null as AppServerEndpoint?, tools)
        spec.turns.attach(connection.controller.turnEngine, generationScope.coroutineContext.job)
        val voiceMemoryDir = config.admin.localBackendDir?.let(::File)
        node.installAdminRpc(
            endpoint = endpoint,
            connection = connection,
            extras = peering?.adminExtras(voiceMemoryDir) ?: NodeAdminExtras(voiceMemoryDir = voiceMemoryDir),
        )
        node.startLocal(endpoint, connection)
        // Paired devices come after this process: binding waits on the network, and the shell must not.
        peering?.let { generationScope.launch { it.offer(node, endpoint) } }
        connection.client?.let { awaitEmbeddedStartup(it.isConnected) }
        return node.inProcessCarrier(endpoint, NODE_IDENTITY)
    }

    private fun unreachable(detail: String) = NodeCarrierException(NodeCarrierFailure.Unreachable(detail))

    companion object {
        /** The one address an embedded node answers. */
        val ADDRESS: NodeAddress = NodeComposition.IN_PROCESS_ADDRESS

        /** The identity the shell sees for its own process's node. */
        val NODE_IDENTITY: NodePeerIdentity = NodePeerIdentity("local-node")
    }
}

/** The same turn admission gate applies before and after the node is offered to paired devices. */
internal fun EmbeddedNodePeering?.endpointParts(placement: AgentPlacementGate): NodeEndpointParts =
    NodeEndpointParts(authPolicy = IrohAuthPolicy.PairedPeersOnly, pairingService = this?.pairing, placement = placement)

// Runtime Ready follows management recovery. Bound only initial carrier publication:
// on timeout expose the normal RPC error and keep the reconnecting node alive for Retry.
internal suspend fun awaitEmbeddedStartup(connected: Flow<Boolean>) {
    withTimeoutOrNull(5.seconds) { connected.first { it } }
}
