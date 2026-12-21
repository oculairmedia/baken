package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.node.diagnostics.CoreDiagnosticsSource
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Owns the desktop's optional diagnostic node within the app process's lifetime: a
 * [CoreNodeActivation] of a desktop-class node over the library the distribution stages into its
 * app resources. [signals] are forwarded to the node while it runs.
 */
class CoreIdentityProcess internal constructor(
    /** The process's scope, which also owns the moves its core starts. */
    internal val processScope: CoroutineScope,
    keys: IrohSecretKeyStore,
    directory: File,
    signals: PlatformSignals,
    runtime: CoreNodeRuntime,
    private val networked: Boolean,
) {
    /** Existing embedders and probes always get the loopback identity. */
    constructor(
        processScope: CoroutineScope,
        keys: IrohSecretKeyStore,
        directory: File,
        signals: PlatformSignals,
        runtime: CoreNodeRuntime,
    ) : this(processScope, keys, directory, signals, runtime, false)

    /** Joining, signing and the endpoint must always use the same identity. */
    internal fun signingKeys(keys: IrohSecretKeyStore): IrohSecretKeyStore = keys.forCoreEndpoint(networked)

    private val activation = CoreNodeActivation(
        processScope,
        signingKeys(keys),
        CoreNodeActivationConfig(
            directory = runtime.scratch?.store ?: directory,
            native = BakenCoreNative(
                CoreNodeSpec(
                    NodeClass.DESKTOP,
                    System.getProperty("jpackage.app-version") ?: "dev",
                    WORKER_THREADS,
                    signals,
                    runtime,
                ),
                bindAddress = if (networked) "0.0.0.0:0" else "127.0.0.1:0",
                locateLibrary = { CoreSliceLaunch.fromSystem().library },
                bootstrap = runtime.scratch?.membership,
                relays = if (runtime.scratch != null) listOf("none") else emptyList(),
            ),
            tag = TAG,
        ),
    )

    /** Published only after the native node starts and verifies the selected endpoint identity. */
    val node: StateFlow<CoreNodeHandle?> = activation.node

    /** Whether the core listens beyond loopback, so a move it starts can reach another device. */
    val reachesPeers: Boolean get() = networked

    /** One admission gate for local and relayed input. Loopback diagnostics never expose move controls. */
    val placementGate: CorePlacementGate = CorePlacementGate { node.value }.also { gate ->
        if (networked) gate.runningNode = { node.value }
    }

    init {
        runtime.bindPlacement(placementGate)
    }

    /**
     * The cron fence (runtime-host-v1 RH-3b.1), served only once the node is asked to run: building this process
     * opens no socket and writes nothing. Until the node runs, its gate admits, as an ungoverned backend does.
     */
    private val cronFence = lazy {
        if (runtime.scratch != null) runtime.serveCronFence(processScope, ProcessHandle.current().pid())
        else runCatching { runtime.serveCronFence(processScope, ProcessHandle.current().pid()) }
            .onFailure { System.err.println("[$TAG] cron fence unavailable (${it.javaClass.simpleName})") }
            .getOrNull()
    }

    /** Resolves the read-only diagnostics port only while the native handle is bound. */
    val diagnostics: Flow<CoreDiagnosticsSource?> = activation.diagnostics

    /** Fence an isolated owned child before its boot summary is available for native startup. */
    internal fun announceCronFence() {
        cronFence.value
    }

    /** Starts after the desktop prewarm without waiting for disk or native code on the UI thread. */
    fun start() {
        announceCronFence()
        activation.start()
    }

    /**
     * Withdraws the binding and finishes native shutdown before process exit. The cron fence stays announced
     * until the native node has stopped, so the App Server can never fire an occurrence ungoverned meanwhile.
     */
    suspend fun shutdown() = stopThenWithdraw(activation::shutdown) { if (cronFence.isInitialized()) cronFence.value?.close() }

    private companion object {
        const val TAG = "BakenCoreIdentity"
        const val WORKER_THREADS = 1u
    }
}

/**
 * Binds the opted-in core node to the host process and stops it before returning. The node gets the
 * host's [signals] while it runs and the [runtime] the platform builds for it. With the flag off,
 * [runtime] is never built, the library is not loaded and no backend lock is taken (runtime-host-v1
 * RH-13).
 */
suspend fun CoroutineScope.withCoreIdentity(
    keys: IrohSecretKeyStore,
    signals: PlatformSignals,
    runtime: () -> CoreNodeRuntime,
    run: (CoreIdentityProcess?) -> Unit,
) {
    val property = System.getProperty("baken.coreNode")
    val env = System.getenv("BAKEN_CORE_NODE")
    val networked = CoreNodeLaunch.networkRequested(property, env)
    val requested = networked || CoreNodeLaunch.identityRequested(property, env)
    val directory = ca.oculair.baken.data.bakenhome.BakenHome.file("core-node")
    val core = if (requested) CoreIdentityProcess(this, keys, directory, signals, runtime(), networked) else null
    try {
        run(core)
    } finally {
        if (core != null) withContext(NonCancellable) { core.shutdown() }
    }
}

/**
 * Stops the native node, then withdraws the cron fence (runtime-host-v1 RH-3b.1), even when stopping fails: the
 * announcement must outlive the node, or the App Server would fire occurrences ungoverned while it stops.
 */
internal suspend fun stopThenWithdraw(stop: suspend () -> Unit, withdraw: () -> Unit) {
    try {
        stop()
    } finally {
        withdraw()
    }
}

/** A networked core and the Kotlin endpoint may be online together. Give each its own key. */
internal fun IrohSecretKeyStore.forCoreEndpoint(networked: Boolean): IrohSecretKeyStore {
    if (!networked) return this
    return IrohSecretKeyStore {
        val seed = loadOrCreate()
        require(seed.size == 32) { "Invalid Iroh seed length" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(seed, mac.algorithm))
        mac.doFinal("baken core node key v1".encodeToByteArray())
    }
}

/** Stops diagnostics before the host resets its identity and reconfigures its connections. */
fun CoroutineScope.resetCoreIdentity(core: CoreIdentityProcess?, reset: () -> Unit) {
    CoreNodeLaunch.resetIdentity(this, core?.let { it::shutdown }, reset)
}
