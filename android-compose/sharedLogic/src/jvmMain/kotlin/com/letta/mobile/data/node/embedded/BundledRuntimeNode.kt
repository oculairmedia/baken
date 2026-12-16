package com.letta.mobile.data.node.embedded

import com.letta.mobile.data.controller.extras.ExternalToolRegistry
import com.letta.mobile.data.node.JvmAppServerHttpClients
import com.letta.mobile.data.node.NodeAdminConfig
import com.letta.mobile.data.controller.node.iroh.push.JvmWebPushHostFactory
import com.letta.mobile.data.node.NodeConfig
import com.letta.mobile.data.node.NodeEndpointConfig
import com.letta.mobile.data.node.NodeLog
import com.letta.mobile.data.node.NodePorts
import com.letta.mobile.data.node.NodeToolsSocket
import com.letta.mobile.data.node.carrier.NodeCarrier
import com.letta.mobile.data.node.host.AppServerProcessSource
import com.letta.mobile.data.node.host.NodeHostBindings
import com.letta.mobile.data.node.info.RuntimePatchSetSource
import com.letta.mobile.data.node.info.RuntimePatchStatusFileSource
import com.letta.mobile.data.node.core.CorePlacementGate
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.runtime.host.LocalAppServerLease
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * A desktop's own node: an [EmbeddedNodeHost] in this process that supervises the bundled letta-code runtime and serves
 * the shell everything an Iroh node serves (host-held shell state, pins, the turn journal and feed, approvals, the
 * subagent registry). The shell reaches it only through its [carrier], as it reaches a node elsewhere over Iroh; the
 * host can observe [running], [restart] it or [stopAndJoin] on exit. Nothing outside holds the node itself.
 *
 * Its platform ports come from [NodeHostBindings.current]: on Windows the bundled child's identity is its PID plus
 * creation time. Its host-held state lives in [stateDirectory].
 *
 * @property ownedProcess the bundled child, so the node proves which process it talks to.
 * @property backendDirectory letta-code's store, read for each generation since Settings may move it.
 * @property appServer leases the bundled App Server for each generation.
 * @property logFile where the node's lines go, tagged, beside the bundled runtime's own.
 * @property stateDirectory the node's host-held state.
 * @property runtimePatchStatusFile where the bundled runtime's patch loader writes its boot summary, read
 *   on every node.info as the node's runtime patch set; null for a runtime without the loader.
 * @property peers who reaches the node besides this process. With [EmbeddedNodePeers.Paired] the node binds on every
 *   interface under its own identity, [NODE_KEY_FILE] in [stateDirectory] (never the key another endpoint of this
 *   process binds), and keeps its pairings beside it.
 */
open class BundledRuntimeNode(
    private val ownedProcess: AppServerProcessSource.Owned,
    private val backendDirectory: () -> File,
    private val appServer: suspend () -> LocalAppServerLease?,
    private val logFile: File,
    val stateDirectory: File = File(System.getProperty("user.home"), ".letta-mobile/node"),
    private val runtimePatchStatusFile: File? = null,
    private val peers: EmbeddedNodePeers = EmbeddedNodePeers.None,
) {
    @Suppress("NoDetachedCoroutineLifecycle") // Lives as long as the host process, like the runtime it supervises.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The tools the node advertises to its runtimes. The window's composition sets it before the first dial; until
     * then the node offers the shared defaults.
     */
    @Volatile
    var tools: () -> ExternalToolRegistry = { ExternalToolRegistry.factoryDefault() }

    private val turns = EmbeddedTurnBindings(AgentPlacementGate.Open)

    /**
     * The gate every turn input passes before it starts a turn (node-protocol-v1 N-4.6a). The host sets it when it runs
     * the Rust core; until then every input is admitted. Read for every input, so a later setting applies at once.
     */
    var placement: AgentPlacementGate
        get() = turns.gate
        set(value) { turns.gate = value }

    private val hostHolder = lazy { EmbeddedNodeHost(spec(), scope).also(::installExitHook) }
    private val host by hostHolder

    private fun installExitHook(node: EmbeddedNodeHost) {
        val lifetime = scope.coroutineContext.job
        if (!lifetime.isActive) return
        val hook = Thread({ stopForExit(node) }, "node-shutdown")
        Runtime.getRuntime().addShutdownHook(hook)
        lifetime.invokeOnCompletion {
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                // Shutdown already began and the JVM is running its hooks.
            }
        }
    }

    /** Only the JVM shutdown hook waits here. A window close leaves the process and its node running. */
    private fun stopForExit(node: EmbeddedNodeHost) {
        val done = CountDownLatch(1)
        scope.coroutineContext.job.invokeOnCompletion { done.countDown() }
        node.close()
        scope.cancel()
        try {
            if (!done.await(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                TaggedFileLog(logFile).error("Node shutdown did not finish within the exit deadline")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** How the shell reaches the node: dial [EmbeddedNodeHost.ADDRESS] on it, as it dials a node over Iroh. */
    val carrier: NodeCarrier get() = host

    /** Whether a generation of the node is running now. */
    val running: StateFlow<Boolean> get() = host.running

    /** Ends the running generation after the runtime restarted on a new port and token; attached shells redial. */
    suspend fun restart() = host.restart()

    /**
     * Permanently stop this node on host Quit, before disposing its App Server. Wait for any startup,
     * peer shutdown, journal cleanup and lease release, even when the caller is being cancelled.
     * Repeated calls await the same lifetime. An unused node stays uninitialized.
     */
    suspend fun stopAndJoin() {
        withContext(NonCancellable) {
            scope.cancel()
            if (hostHolder.isInitialized()) host.stopAndJoin()
            scope.coroutineContext.job.join()
        }
    }

    /** The node's composition: its state in [stateDirectory] and the App Server [appServer] leases. */
    fun spec(): EmbeddedNodeSpec = EmbeddedNodeSpec(
        config = { nodeConfig(backendDirectory()) },
        ports = nodePorts(NodeHostBindings.current()),
        tools = { tools() },
        appServer = appServer,
        placement = turns,
        peers = peers,
    ).also { spec -> spec.runningCore = { (placement as? CorePlacementGate)?.runningNode?.invoke() } }

    private fun nodeConfig(backendDirectory: File): NodeConfig = NodeConfig(
        modelExposureFile = File(stateDirectory, "model-exposure.json").path,
        requestTimeoutMs = REQUEST_TIMEOUT_MS,
        endpoint = endpointConfig(),
        admin = NodeAdminConfig(
            subagentRegistryFile = File(stateDirectory, "subagent-registry.json").path,
            localBackendDir = backendDirectory.absolutePath,
        ),
    )

    private fun endpointConfig(): NodeEndpointConfig = when (peers) {
        // Never bound: only this process reaches the node.
        EmbeddedNodePeers.None -> NodeEndpointConfig(bindAddr = LOOPBACK_ANY_PORT)
        // Reached by paired devices on any network the computer is on, or through a relay.
        EmbeddedNodePeers.Paired -> NodeEndpointConfig(
            bindAddr = ANY_INTERFACE_ANY_PORT,
            secretKeyPath = File(stateDirectory, NODE_KEY_FILE).path,
        )
    }

    /** The local tools socket stays off: the host runs agent tools natively, so nothing needs the endpoint. */
    private fun nodePorts(bindings: NodeHostBindings) = NodePorts(
        httpClients = JvmAppServerHttpClients,
        log = TaggedFileLog(logFile),
        processIdentity = bindings.processIdentity(ownedProcess),
        toolsSocket = NodeToolsSocket.None,
        webPush = JvmWebPushHostFactory,
        runtimePatches = runtimePatchStatusFile
            ?.let { file -> RuntimePatchStatusFileSource { file.takeIf(File::isFile)?.readText() } }
            ?: RuntimePatchSetSource.Unknown,
    )

    private class TaggedFileLog(private val file: File) : NodeLog {
        override fun info(line: String) = append("[node] $line")

        override fun error(line: String) = append("[node] ERROR $line")

        private fun append(line: String) {
            try {
                file.parentFile?.mkdirs()
                file.appendText(line + "\n")
            } catch (_: IOException) {
                // A log that cannot be written must never take the node down.
            }
        }
    }

    companion object {
        /** The node's own Iroh identity key, in its state directory. */
        const val NODE_KEY_FILE = "iroh-node.key"

        private const val STOP_TIMEOUT_SECONDS = 5L
        private const val REQUEST_TIMEOUT_MS = 30_000L
        private const val LOOPBACK_ANY_PORT = "127.0.0.1:0"
        private const val ANY_INTERFACE_ANY_PORT = "0.0.0.0:0"
    }
}
