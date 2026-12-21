package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.JvmAppServerHttpClients
import ca.oculair.baken.data.node.NodeAdminConfig
import ca.oculair.baken.data.node.NodeAdminExtras
import ca.oculair.baken.data.node.NodeAppServerConnection
import ca.oculair.baken.data.node.NodeComposition
import ca.oculair.baken.data.node.NodeConfig
import ca.oculair.baken.data.node.NodeEndpointConfig
import ca.oculair.baken.data.node.NodeEndpointParts
import ca.oculair.baken.data.node.NodeLog
import ca.oculair.baken.data.node.NodePorts
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.node.core.toShareText
import ca.oculair.baken.data.node.core.withCoreIdentity
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.runtime.host.ownedLocalAppServerHost
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

/** Forked only by scratchMoveTest. The parent gives each JVM a new directory and an allowlisted environment. */
internal object ScratchWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        check(!CoreSliceLaunch.fromSystem().requested)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val worker = Worker(scope, File(args.single()))
            runBlocking { worker.run() }
        } finally {
            scope.cancel()
        }
    }
}

private class Worker(private val scope: CoroutineScope, private val dir: File) {
    private val membership = dir.parentFile.resolve("membership")
    private val key = dir.resolve("shell.key")
    private val signals = PlatformSignals(flowOf(true), emptyFlow())
    private val writer = ScratchWriter(dir, membership, dir.resolve("identity").readText())
    private val runtime = WorkerRuntime(scope, dir, writer)
    private val node = NodeComposition(
        NodeConfig(
            dir.resolve("exposure.json").path, 60_000,
            NodeEndpointConfig("127.0.0.1:0", key.path, IrohRelayConfig.Disabled),
            NodeAdminConfig(localBackendDir = writer.backend.path),
        ),
        NodePorts(JvmAppServerHttpClients, Quiet), scope,
    )

    suspend fun run() {
        if (dir.name == "host") host() else desktop()
    }

    private suspend fun host() {
        val network = HeadlessCoreNetwork(key, "0.0.0.0:0", true, membership)
        val library = checkNotNull(CoreSliceLaunch.fromSystem().library)
        val host = AlwaysOnCore(scope, runtime, writer.store, library, signals, network)
        host.installControls(node)
        try {
            serve(host.placement) { host.start(it.controller) }
        } finally {
            host.shutdown()
        }
    }

    private suspend fun desktop() {
        scope.withCoreIdentity(FileIrohSecretKeyStore(key.path), signals, runtime::create) { identity ->
            val desktop = checkNotNull(identity)
            check(desktop.reachesPeers)
            node.runningCore = { desktop.node.value }
            desktop.announceCronFence()
            runBlocking {
                serve(desktop.placementGate) {
                    runtime.turns.install(it.controller.turnEngine)
                    desktop.start()
                    desktop.node.filterNotNull().first()
                }
            }
        }
    }

    private suspend fun serve(gate: AgentPlacementGate, bind: suspend (NodeAppServerConnection) -> Unit) {
        val client = dir.resolve("client.id").readText()
        val peers = InMemoryPairedPeerStore()
        peers.save(PairedPeer(client, "trial", 0L, capabilities = setOf(IrohPeerCapabilities.ADMIN_FULL)))
        val pairing = IrohPairingService(peers)
        val endpoint = node.endpoint(NodeEndpointParts(IrohAuthPolicy.PairedPeersOnly, pairing, placement = gate))
        endpoint.create()
        val lease = runtime.appServer.acquire()
        try {
            val probe = FenceProbe(runtime, gate)
            probe.deny(AgentId("missing-core"))
            val connection = node.connect(lease, ExternalToolRegistry.factoryDefault())
            bind(connection)
            node.installAdminRpc(endpoint, connection, NodeAdminExtras(pairing))
            node.start(endpoint, connection)
            val handle = checkNotNull(node.runningCore())
            dir.resolve("backend.path").writeText(writer.backend.path)
            dir.resolve("ticket").writeText(endpoint.ticketString())
            dir.resolve("core.peer").writeText(handle.address().toShareText())
            commands(handle, probe)
        } finally {
            endpoint.shutdown()
            lease.close()
            runtime.appServer.stopByUser()
        }
    }

    private suspend fun commands(handle: CoreNodeHandle, probe: FenceProbe) {
        println("SCRATCH ready")
        while (true) {
            val request = readlnOrNull()?.split(' ') ?: return
            when (request.first()) {
                "connect" -> handle.connect(parsePeerAddress(request[1]))
                "online" -> handle.presenceViews().first { peers -> peers.any { it.online && it.nodeId == request[1] } }
                "queue" -> probe.queue(AgentId(request[1]))
                "deny" -> probe.deny(AgentId(request[1]))
                "moving" -> handle.replication(AgentId(request[1])).filterNotNull().first { it.state == "moving" }
                "epoch" -> handle.replication(AgentId(request[1])).filterNotNull().first {
                    it.state == "active" && it.epoch == request[2].toULong() && it.holder == request[3]
                }
                "stop" -> return
                else -> error("Unknown trial command")
            }
            println("SCRATCH done")
        }
    }

    private object Quiet : NodeLog {
        override fun info(line: String) = Unit
        override fun error(line: String) = Unit
    }
}

private class WorkerRuntime(scope: CoroutineScope, private val dir: File, private val writer: ScratchWriter) : CoreNodeRuntimeBindings() {
    override val turns = TurnLedgerRegistry()
    override fun backendDir() = writer.backend
    override fun launchEnvironment(): Map<String, String> = System.getenv()
    override fun lettaEntryPoint() = File(System.getenv("LETTA_CLI_PATH_REAL"))
    override fun patchStatusFile() = dir.resolve("lcp-patches.status")
    override fun runtimeProfileDirectory() = dir.resolve("runtime-profiles")
    override val appServer = ownedLocalAppServerHost(
        listOf(lettaEntryPoint().path), writer.backend.path, scope, ::profileLaunchEnvironment,
    ) { line -> if (line.contains("[letta-code-patch]")) System.err.println(line) }

    init {
        reserve(writer)
        val provider = writer.backend.resolve("providers").apply { check(mkdir()) }
        dir.resolve("auth.json").copyTo(provider.resolve("auth.json"))
    }
}
