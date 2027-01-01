package ca.oculair.baken.data.node.core.runtime

import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.NodeComposition
import ca.oculair.baken.data.node.core.BakenCoreNative
import ca.oculair.baken.data.node.core.CoreNodeActivation
import ca.oculair.baken.data.node.core.CoreNodeActivationConfig
import ca.oculair.baken.data.node.core.CoreNodeRuntime
import ca.oculair.baken.data.node.core.CoreNodeSpec
import ca.oculair.baken.data.node.core.CorePlacementGate
import ca.oculair.baken.data.node.core.EngineTurnLedger
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.UniffiCoreNode
import ca.oculair.baken.data.node.core.forCoreEndpoint
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.core.toShareText
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.node.placement.refusalFields
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * One opted-in, always-on host with a persistent key and a loopback core by default. Both the peer
 * endpoint and its controller use [placement]. The host starts serving only after [start] returns.
 */
class AlwaysOnCore internal constructor(
    private val activation: CoreNodeActivation,
    private val turns: TurnLedgerRegistry,
    private val network: HeadlessCoreNetwork? = null,
    cron: CronFenceBinding? = null,
) {
    /** Bind the owned App Server and its turn registry to the packaged native library. */
    constructor(
        scope: CoroutineScope,
        bindings: CoreNodeRuntimeBindings,
        directory: File,
        library: File,
        signals: PlatformSignals,
    ) : this(scope, bindings, HostLaunch(directory, library, signals, null))

    /** With [network], keep the Kotlin endpoint online under its original key and derive a separate core key. */
    constructor(
        scope: CoroutineScope,
        bindings: CoreNodeRuntimeBindings,
        directory: File,
        library: File,
        signals: PlatformSignals,
        network: HeadlessCoreNetwork?,
    ) : this(scope, bindings, HostLaunch(directory, library, signals, network))

    private constructor(scope: CoroutineScope, bindings: CoreNodeRuntimeBindings, launch: HostLaunch) : this(
        scope, bindings, launch, bindings.create(),
    )

    private constructor(
        scope: CoroutineScope,
        bindings: CoreNodeRuntimeBindings,
        launch: HostLaunch,
        runtime: CoreNodeRuntime,
    ) : this(
        launch.activation(scope, runtime),
        requireNotNull(bindings.turns as? TurnLedgerRegistry) { "Host requires a live turn registry" },
        launch.network,
        CronFenceBinding(runtime, scope),
    ) {
        if (network?.joined == null) turns.moveProbe = { agent ->
            checkNotNull(bindings.appServer.currentConnection { url, token, alive ->
                ca.oculair.baken.data.node.joinwriter.HostMoveActivity.open(bindings.backendDir(), url, token, agent, alive)
            }) { "No running App Server" }
        }
    }

    /** Only an explicitly networked host exposes placement controls to authenticated administrators. */
    fun installControls(composition: NodeComposition) {
        if (network != null) composition.runningCore = { activation.node.value }
    }

    /** The verified, live core address for operators. Loopback diagnostics publish nothing. */
    suspend fun peerText(): String? = if (network == null) null else checkNotNull(activation.node.value).address().toShareText()

    private var ledger: AutoCloseable? = null
    private val gate = CorePlacementGate { activation.node.value }.also {
        if (cron?.managed == true) it.manage(turns) { activation.node.value }
    }

    /** An opted-in host cannot silently switch to ungoverned execution during shutdown. */
    val placement: AgentPlacementGate = AgentPlacementGate { agent ->
        val node = activation.node.value
        val decision = gate.admission(agent)
        if (node != null && node === activation.node.value && node.isRunning) decision else InputAdmission.Unavailable
    }

    /**
     * The cron fence (runtime-host-v1 RH-3b), announced before the owned App Server starts: until the core runs,
     * [placement] answers unavailable and every cron occurrence is skipped rather than run ungoverned.
     */
    private val cronFence: AutoCloseable? = cron?.serve(placement)

    /**
     * Maintain a direct session with an active co-member. A local operator can request a new
     * receipt with the live identity, effective grants and the core's actual move parity string.
     */
    suspend fun connectMember(peerText: String, receipt: File?) {
        val config = checkNotNull(network)
        val node = checkNotNull(activation.node.value)
        val self = node.address().nodeId
        val peer = parsePeerAddress(peerText)
        config.joined?.verify(self, peer.nodeId)
        require(peer.nodeId != self)
        if (config.directOnly && peer.relay != null) {
            require(peer.direct.isNotEmpty()) { "Direct-only mode needs an address for this relay peer" }
            peer.relay = null
        }
        val view = node.membership()
        val active = view.members.filter { it.status == MemberStatus.ACTIVE }
        require(active.any { it.nodeId == peer.nodeId }) { "Core peer is not an active member" }
        node.connect(peer)
        if (receipt != null) {
            val parity = (node as UniffiCoreNode).runtimeParity()
            val status = buildJsonObject {
                put("node_id", self)
                put("constellation", view.constellation)
                put("parity", parity)
                put("active", buildJsonObject {
                    active.forEach { member ->
                        putJsonArray(member.nodeId) {
                            member.capabilities.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                        }
                    }
                })
            }
            Files.writeString(receipt.toPath(), status.toString(), CREATE_NEW)
        }
    }

    /**
     * Attach the exact engine serving peer requests before starting the core. A start that times out
     * or is cancelled stops the activation and uninstalls its ledger, so a late node cannot open
     * placement and a retry starts clean. Placement stays closed after a failed start.
     */
    suspend fun start(controller: DefaultAppServerController) {
        check(ledger == null)
        val engine = controller.turnEngine
        engine.placementRefusal = { id -> placement.admission(AgentId(id)).refusalFields() }
        ledger = turns.install(EngineTurnLedger(engine))
        activate()
    }

    internal fun startedHandle() = checkNotNull(activation.node.value)

    internal suspend fun startJoined(): ca.oculair.baken.data.node.core.CoreNodeHandle {
        check(network?.joined != null && ledger == null)
        activate()
        return checkNotNull(activation.node.value)
    }

    private suspend fun activate() {
        activation.start()
        val started = try {
            withTimeoutOrNull(START_TIMEOUT_MS) { activation.node.first { it != null } }
        } catch (cancelled: CancellationException) {
            abandonStart()
            throw cancelled
        }
        if (started == null) {
            abandonStart()
            error("The requested host core could not start")
        }
    }

    private suspend fun abandonStart() = withContext(NonCancellable) {
        try {
            activation.stop()
        } finally {
            ledger?.close()
            ledger = null
        }
    }

    /** Stop after draining peers and before closing the owned App Server. */
    suspend fun shutdown() {
        try {
            activation.shutdown()
        } finally {
            cronFence?.close()
            ledger?.close()
            ledger = null
        }
    }

    private companion object {
        const val START_TIMEOUT_MS = 30_000L
    }
}

/** The runtime whose cron fence an owned host serves, and the scope that serves it. */
internal class CronFenceBinding(private val runtime: CoreNodeRuntime, private val scope: CoroutineScope) {
    val managed: Boolean = runtime.scratch != null

    fun serve(placement: AgentPlacementGate): AutoCloseable? {
        runtime.cronFence.gate = placement
        if (managed) return runtime.serveCronFence(scope, ProcessHandle.current().pid())
        return runCatching { runtime.serveCronFence(scope, ProcessHandle.current().pid()) }
            .onFailure { System.err.println("[BakenAlwaysOnCore] cron fence unavailable (${it.javaClass.simpleName})") }
            .getOrNull()
    }
}

/** Files, signals and optional network settings for one owned host. */
private class HostLaunch(
    private val directory: File,
    private val library: File,
    private val signals: PlatformSignals,
    val network: HeadlessCoreNetwork?,
) {
    private fun endpointKeys(): IrohSecretKeyStore {
        val config = network ?: return FileIrohSecretKeyStore(directory.resolve("iroh-core.key").path)
        val pins = config.joined ?: return FileIrohSecretKeyStore(config.endpointKey.path).forCoreEndpoint(true)
        return IrohSecretKeyStore {
            check(pins.current())
            pins.key().also { require(it.size == 32) }
        }
    }

    fun activation(scope: CoroutineScope, runtime: CoreNodeRuntime): CoreNodeActivation {
        if (network?.joined != null) {
            check(runtime.scratch != null)
            runtime.deferJoinedStart()
        }
        runtime.scratch?.let { writer ->
            require(network?.allowsScratch(writer.membership) == true && directory == writer.store)
        }
        return CoreNodeActivation(
            scope,
            endpointKeys(),
            CoreNodeActivationConfig(
                directory,
                BakenCoreNative(
                    CoreNodeSpec(NodeClass.ALWAYS_ON, "headless", 1u, signals, runtime),
                    bindAddress = network?.hostBindAddress() ?: "127.0.0.1:0",
                    locateLibrary = { library.takeIf(File::isFile) },
                    relays = if (network?.directOnly == true) listOf("none") else emptyList(),
                    bootstrap = network?.membership,
                ),
                "BakenAlwaysOnCore",
            ),
        )
    }
}
