package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.HmacPairQrSigner
import ca.oculair.baken.data.controller.node.iroh.PairingQrConfig
import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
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
import ca.oculair.baken.data.node.core.CoreIdentityProcess
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.policy.EmbeddedNodePolicy
import ca.oculair.baken.data.node.managed.ManagedPairMember
import ca.oculair.baken.data.node.managed.ManagedPairProvisioner
import ca.oculair.baken.data.node.managed.ManagedRootMode
import ca.oculair.baken.data.node.managed.ManagedRootSpec
import ca.oculair.baken.data.node.managed.ManagedWriterRoot
import ca.oculair.baken.data.node.core.forCoreEndpoint
import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.node.managed.readManagedPairKey
import ca.oculair.baken.data.node.managed.withManagedPairEnrollment
import ca.oculair.baken.data.node.core.toShareText
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.runtime.host.JvmLocalAppServerLauncher
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import ca.oculair.baken.data.runtime.host.LocalAppServerLaunch
import ca.oculair.baken.data.runtime.host.LocalAppServerLease
import ca.oculair.baken.data.runtime.supervisor.RuntimeCrashPolicy
import ca.oculair.baken.data.runtime.supervisor.RuntimeCrashPolicyConfig
import ca.oculair.baken.data.transport.appserver.AppServerDiscovery
import ca.oculair.baken.data.transport.http.JvmHttpClients
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
            runBlocking { launchWorker(scope, args) }
        } finally {
            scope.cancel()
        }
    }
}

private suspend fun launchWorker(scope: CoroutineScope, args: Array<String>) {
    check(args.size == 3 && args[2] == "runtime-host-v3") { "Unsupported managed launcher version" }
    check(!EmbeddedNodePolicy.desktopExplicitlyOff(System.getProperty("baken.coreNode") ?: System.getenv("BAKEN_CORE_NODE")))
    val dir = File(args[0])
    val mode = ManagedRootMode.valueOf(args[1])
    val library = checkNotNull(CoreSliceLaunch.fromSystem().library) { "Missing managed core library" }
    System.setProperty("uniffi.component.baken_core.libraryOverride", library.absolutePath)
    val identity = dir.resolve("identity").readText()
    val key = readManagedPairKey(dir.resolve("shell.key"))
    check(nodeIdOfSecretKey(key.forCoreEndpoint(true).loadOrCreate()) == identity) { "Managed key changed" }
    val pair = dir.parentFile
    val member = if (dir.name == "host") ManagedPairMember.HOST else ManagedPairMember.DESKTOP
    val spec = ManagedRootSpec(dir.resolve("managed"), pair.resolve("membership"), identity, mode, member)
    withManagedPairEnrollment(scope, pair, scratchPairAlpn, { ticket ->
        println("SCRATCH pairing $ticket")
        val proof = readlnOrNull()?.split(' ')
        check(proof?.size == 2) { "No signed Desktop proof" }
        NodeCoreBinding(proof[0], proof[1])
    }) { enrollment, host, desktop ->
        val provisioner = ManagedPairProvisioner(
            enrollment,
            pair.resolve("host/managed").toPath(),
            pair.resolve("desktop/managed").toPath(),
        )
        ManagedWriterRoot.open(spec, provisioner.authorize(host, desktop, spec)).use { owner ->
            val worker = Worker(scope, WorkerConfig(dir, key, library, owner.handoff()), owner)
            owner.sealStopped(worker.run())
        }
    }
}

private class WorkerConfig(val dir: File, val keys: FixedIrohSecretKeyStore, val library: File, val writer: ScratchWriter)

private class Worker(
    private val scope: CoroutineScope,
    private val config: WorkerConfig,
    private val owner: ManagedWriterRoot,
) {
    private val dir = config.dir
    private val key = dir.resolve("shell.key")
    private val signals = PlatformSignals(flowOf(true), emptyFlow())
    private val writer = config.writer
    private val runtime = WorkerRuntime(scope, dir, writer, owner)
    private val node = NodeComposition(
        NodeConfig(
            dir.resolve("exposure.json").path, 60_000,
            NodeEndpointConfig("${System.getenv("SCRATCH_PHONE_BIND") ?: "127.0.0.1"}:0", key.path, IrohRelayConfig.Disabled),
            NodeAdminConfig(localBackendDir = writer.backend.path),
        ),
        NodePorts(JvmAppServerHttpClients, Quiet), scope,
    )

    suspend fun run(): ProcessHandle {
        try {
            if (dir.name == "host") host() else desktop()
            check(runtime.child?.isAlive == true) { "Managed child exited before shutdown" }
        } finally {
            runtime.stopChild()
        }
        return checkNotNull(runtime.child).toHandle()
    }

    private suspend fun host() {
        val network = HeadlessCoreNetwork(key, "0.0.0.0:0", true, writer.membership)
        val host = AlwaysOnCore(scope, runtime, writer.store, config.library, signals, network)
        host.installControls(node)
        try {
            serve(host.placement) { host.start(it.controller) }
        } finally {
            host.shutdown()
        }
    }

    private suspend fun desktop() {
        val desktop = CoreIdentityProcess(scope, config.keys, writer.store, signals, runtime.create(), networked = true)
        node.runningCore = { desktop.node.value }
        try {
            desktop.announceCronFence()
            serve(desktop.placementGate) {
                runtime.turns.install(it.controller.turnEngine)
                desktop.start()
                desktop.node.filterNotNull().first()
            }
        } finally {
            withContext(NonCancellable) { desktop.shutdown() }
        }
    }

    private suspend fun serve(gate: AgentPlacementGate, bind: suspend (NodeAppServerConnection) -> Unit) {
        val client = dir.resolve("client.id").readText()
        val peers = InMemoryPairedPeerStore()
        peers.save(PairedPeer(client, "trial", 0L, capabilities = setOf(IrohPeerCapabilities.ADMIN_FULL)))
        System.getenv("SCRATCH_PHONE_PUBLIC_ID")?.let {
            check(it.matches(SCRATCH_PHONE_ID) && it != client)
            peers.save(PairedPeer(it, "scratch phone", 0L, capabilities = setOf(IrohPeerCapabilities.ADMIN_FULL)))
        }
        val pairing = IrohPairingService(peers)
        val endpoint = node.endpoint(NodeEndpointParts(IrohAuthPolicy.PairedPeersOnly, pairing, placement = gate))
        endpoint.create()
        try {
            val lease = runtime.acquireChild()
            val probe = FenceProbe(runtime, gate)
            probe.deny(AgentId("missing-core"))
            val connection = node.connect(lease, ExternalToolRegistry.factoryDefault())
            bind(connection)
            owner.admitWork()
            val qr = if (System.getenv("SCRATCH_PHONE_SIGNED_INVITES") == "1") {
                check(System.getenv("SCRATCH_PHONE_PUBLIC_ID") == null)
                PairingQrConfig(HmacPairQrSigner(config.keys), endpoint.nodeIdHex(), endpoint::ticketString)
            } else null
            node.installAdminRpc(endpoint, connection, NodeAdminExtras(pairing, pairingQr = qr))
            node.start(endpoint, connection)
            val handle = checkNotNull(node.runningCore())
            dir.resolve("backend.path").writeText(writer.backend.path)
            IrohSecretKeyStores.writeOwnerOnly(dir.resolve("ticket").toPath(), endpoint.ticketString())
            dir.resolve("core.peer").writeText(handle.address().toShareText())
            commands(handle, probe)
        } finally {
            withContext(NonCancellable) { endpoint.shutdown() }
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

private class WorkerRuntime(
    scope: CoroutineScope,
    private val dir: File,
    private val writer: ScratchWriter,
    owner: ManagedWriterRoot,
) : CoreNodeRuntimeBindings() {
    override val turns = TurnLedgerRegistry()
    override fun backendDir() = writer.backend
    override fun launchEnvironment(): Map<String, String> = System.getenv()
    override fun lettaEntryPoint() = File(System.getenv("LETTA_CLI_PATH_REAL"))
    override fun patchStatusFile() = dir.resolve("lcp-patches.status")
    override fun runtimeProfileDirectory() = dir.resolve("runtime-profiles")
    @Volatile var child: Process? = null
        private set
    private var lease: LocalAppServerLease? = null

    private val jvmLauncher = JvmLocalAppServerLauncher(onSpawned = { child = it })
    private val admittedLauncher = object : LocalAppServerLauncher by jvmLauncher {
        override fun start(launch: LocalAppServerLaunch, tokenFile: String, token: String) = owner.duringStartup {
            jvmLauncher.start(launch, tokenFile, token)
        }
    }

    override val appServer = LocalAppServerHost(
        launcher = admittedLauncher,
        launch = ::ownedLaunch,
        readyz = AppServerDiscovery(JvmHttpClients.create())::readyz,
        scope = scope,
        logLine = { line -> if (line.contains("[letta-code-patch]")) System.err.println(line) },
        policy = RuntimeCrashPolicy(RuntimeCrashPolicyConfig(maxCrashesInWindow = 1)),
    )

    init {
        reserve(writer)
        check(System.getenv("LMSTUDIO_API_KEY") == null && System.getenv("LMSTUDIO_BASE_URL") == null)
        val provider = writer.backend.resolve("providers")
        if (!provider.isDirectory) {
            check(provider.mkdir())
            dir.resolve("auth.json").copyTo(provider.resolve("auth.json"))
        }
    }

    private fun ownedLaunch() = LocalAppServerLaunch(
        command = listOf(lettaEntryPoint().path), backendDir = writer.backend.path,
        environment = profileLaunchEnvironment() + mapOf(
            "LMSTUDIO_BASE_URL" to dir.resolve("model.url").readText(), "LMSTUDIO_API_KEY" to "lm-studio",
        ),
    )

    suspend fun acquireChild(): LocalAppServerLease = appServer.acquire().also { lease = it }

    fun stopChild() {
        val processes = child?.descendants()?.use { it.toList() }.orEmpty()
        appServer.close()
        lease?.close()
        check(child?.isAlive != true && processes.none { it.isAlive }) { "Managed child did not stop" }
    }
}
