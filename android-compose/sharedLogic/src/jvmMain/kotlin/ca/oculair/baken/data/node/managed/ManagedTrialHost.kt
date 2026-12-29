package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.node.core.policy.EmbeddedNodePolicy
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.TurnLedgerRegistry

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.JvmAppServerHttpClients
import ca.oculair.baken.data.node.NodeAdminConfig
import ca.oculair.baken.data.node.NodeAdminExtras
import ca.oculair.baken.data.node.NodeComposition
import ca.oculair.baken.data.node.NodeConfig
import ca.oculair.baken.data.node.NodeEndpointConfig
import ca.oculair.baken.data.node.NodeEndpointParts
import ca.oculair.baken.data.node.NodeLog
import ca.oculair.baken.data.node.NodePorts
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLaunch
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import ca.oculair.baken.data.runtime.host.LocalAppServerLease
import ca.oculair.baken.data.runtime.supervisor.RuntimeCrashPolicy
import ca.oculair.baken.data.runtime.supervisor.RuntimeCrashPolicyConfig
import ca.oculair.baken.data.transport.appserver.AppServerDiscovery
import ca.oculair.baken.data.transport.http.JvmHttpClients
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

/** Explicit installer-only trial. All writer authority comes from the live enrollment carrier. */
public suspend fun runManagedTrialHost(
    scope: CoroutineScope,
    launch: ManagedTrialHostLaunch,
    exchange: suspend (String) -> NodeCoreBinding,
    awaitStop: suspend () -> Unit,
): Unit = coroutineScope {
    val generation = coroutineContext.job
    with(launch) {
        check(!EmbeddedNodePolicy.desktopExplicitlyOff(System.getProperty("baken.coreNode") ?: System.getenv("BAKEN_CORE_NODE")))
        check(!CoreSliceLaunch.fromSystem().requested)
        System.setProperty("uniffi.component.baken_core.libraryOverride", library.absolutePath)
        val dir = pair.resolve("host")
        val spec = ManagedRootSpec(dir.resolve("managed"), pair.resolve("membership"), hostId,
            if (reopen) ManagedRootMode.REOPEN else ManagedRootMode.PROVISION, ManagedPairMember.HOST)
        withManagedPairEnrollment(scope, pair, "baken/managed-trial/1".encodeToByteArray(), {
            exchange(it.toString())
        }, onRetired = { generation.cancel(CancellationException("Managed membership retired")) }) { enrollment, host, desktop ->
            check(host == hostId && desktop == desktopId) { "Managed pair identity mismatch" }
            val provisioner = ManagedPairProvisioner(enrollment, spec.root.toPath(), pair.resolve("desktop/managed").toPath())
            ManagedWriterRoot.open(spec, provisioner.authorize(host, desktop, spec)).use { owner ->
                val runtime = TrialRuntime(scope, owner.handoff(), owner, child, entry, dir,
                    stageManagedProfiles(spec.root, child, entry))
                runManagedNode(runtime, library, enrollment.pairing, control = { _, _ -> awaitStop() })
                generation.ensureActive()
                owner.sealStopped(checkNotNull(runtime.child).toHandle())
            }
        }
    }
}

internal suspend fun runManagedNode(
    runtime: TrialRuntime,
    library: File,
    pairing: IrohPairingService,
    settings: ManagedHostSettings? = null,
    join: ManagedJoinService? = null,
    control: suspend (AlwaysOnCore, () -> String?) -> Unit,
    openGeneration: ((AlwaysOnCore) -> ca.oculair.baken.data.node.core.device.GenerationHost)? = null,
) {
    val dir = runtime.directory
    val scope = runtime.scope
    val owner = runtime.owner
    val bind = settings?.bind
    val relay = settings?.relay == true
    val writer = runtime.writer
    val key = dir.resolve("shell.key")
    val fallback = managedDefaultBind(relay)
    val node = NodeComposition(NodeConfig(dir.resolve("exposure.json").path, 60_000,
        NodeEndpointConfig(bind?.shell ?: fallback, key.path,
            if (relay) IrohRelayConfig.Default else IrohRelayConfig.Disabled),
        NodeAdminConfig(localBackendDir = writer.backend.path)), NodePorts(JvmAppServerHttpClients, TrialLog), scope)
    val network = if (join == null) HeadlessCoreNetwork(key, "0.0.0.0:0", true, writer.membership)
        else HeadlessCoreNetwork(key, writer.membership, bind?.core ?: fallback, relay)
    val core = AlwaysOnCore(scope, runtime, writer.store, library,
        PlatformSignals(flowOf(true), emptyFlow()), network)
    core.installControls(node)
    val endpoint = node.endpoint(NodeEndpointParts(IrohAuthPolicy.PairedPeersOnly, pairing, placement = core.placement,
        protocolHandlers = join?.handlers.orEmpty()))
    var lease: LocalAppServerLease? = null
    try {
        endpoint.createWithRelayWait(bounded = false, waitForRelay = !relay)
        val acquired = runtime.appServer.acquire().also { lease = it }
        val connection = node.connect(acquired, ExternalToolRegistry.factoryDefault())
        core.start(connection.controller)
        owner.checkpointStore()
        owner.admitWork()
        if (join != null) {
            node.feedJournal.bindHolderLifecycle(endpoint)
            join.attachRecords(core.startedHandle(), node.feedJournal.holderRecordSink)
            join.start(checkNotNull(openGeneration)(core))
            endpoint.remoteInput = join.remoteInput(core.startedHandle())
        }
        node.installAdminRpc(endpoint, connection, NodeAdminExtras(pairing))
        node.start(endpoint, connection)
        owner.reportRecovery()
        control(core, if (relay) endpoint::relayTicketString else endpoint::ticketString)
        check(runtime.child?.isAlive == true) { "Managed child exited" }
    } finally {
        withContext(NonCancellable) {
            try { try { join?.shutdown() } finally { core.shutdown() } } finally {
                try { endpoint.shutdown() } finally {
                    try { runtime.stop() } finally { lease?.close() }
                }
            }
        }
    }
}

internal class TrialRuntime(
    val scope: CoroutineScope, val writer: ScratchWriter, val owner: ManagedWriterRoot,
    private val executable: File, private val entry: File, private val dir: File,
    private val profiles: Map<String, String>,
    /** The trial's child is a launcher of its own; the managed host starts Node, which needs the entry script. */
    private val command: List<String> = listOf(executable.path),
    hostOnly: Boolean = false,
) : CoreNodeRuntimeBindings() {
    val directory: File get() = dir
    override val turns = TurnLedgerRegistry()
    override fun backendDir() = writer.backend
    override fun lettaEntryPoint() = entry
    // The child gets no inherited environment, so the pinned Letta Code would update itself without the switch.
    override fun launchEnvironment() = mapOf(
        "PATH" to System.getenv("PATH").orEmpty(), "HOME" to dir.path, "DISABLE_AUTOUPDATER" to "1",
    ) + profiles
    override fun runtimeProfileDirectory() = dir.resolve("runtime-profiles").takeIf { profiles.isEmpty() }
    override fun patchStatusFile() = profiles["LETTA_PATCH_STATUS_FILE"]?.let(::File) ?: dir.resolve("lcp-patches.status")
    @Volatile var child: Process? = null
        private set
    private val launcher = ManagedTrialLauncher(hostOnly) {
        child = it
        owner.recordChild(it)
    }
    private val admitted = object : LocalAppServerLauncher by launcher {
        override fun start(launch: LocalAppServerLaunch, tokenFile: String, token: String) = owner.duringStartup {
            launcher.start(launch, tokenFile, token)
        }
    }
    override val appServer = LocalAppServerHost(
        launcher = admitted,
        launch = { LocalAppServerLaunch(command = command, backendDir = writer.backend.path,
            environment = launchEnvironment() + profileLaunchEnvironment(), workingDirectory = dir.path) },
        readyz = AppServerDiscovery(JvmHttpClients.create())::readyz,
        scope = scope, logLine = {},
        policy = RuntimeCrashPolicy(RuntimeCrashPolicyConfig(maxCrashesInWindow = 1)),
    )
    init { reserve(writer) }
    fun stop() {
        val descendants = child?.descendants()?.use { it.toList() }.orEmpty()
        try { appServer.close() } finally { launcher.stopOwned() }
        check(child?.isAlive != true && descendants.none { it.isAlive }) { "Managed child did not stop" }
    }
}

private object TrialLog : NodeLog {
    override fun info(line: String) = Unit
    override fun error(line: String) = Unit
}
