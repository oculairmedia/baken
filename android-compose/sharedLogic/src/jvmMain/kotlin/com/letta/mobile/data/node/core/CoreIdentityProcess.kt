package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.data.node.diagnostics.CoreDiagnosticsSource
import java.io.File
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
class CoreIdentityProcess(
    processScope: CoroutineScope,
    keys: IrohSecretKeyStore,
    directory: File,
    signals: PlatformSignals,
    runtime: CoreNodeRuntime,
) {
    private val activation = CoreNodeActivation(
        processScope,
        keys,
        CoreNodeActivationConfig(
            directory = directory,
            native = BakenCoreNative(
                CoreNodeSpec(
                    NodeClass.DESKTOP,
                    System.getProperty("jpackage.app-version") ?: "dev",
                    WORKER_THREADS,
                    signals,
                    runtime,
                ),
                locateLibrary = { CoreSliceLaunch.fromSystem().library },
            ),
            tag = TAG,
        ),
    )

    /** Published only after the native node starts with the host's existing identity. */
    val node: StateFlow<CoreNodeHandle?> = activation.node

    init {
        runtime.bindPlacement(CorePlacementGate { node.value })
    }

    /** Resolves the read-only diagnostics port only while the native handle is bound. */
    val diagnostics: Flow<CoreDiagnosticsSource?> = activation.diagnostics

    /** Starts after the desktop prewarm without waiting for disk or native code on the UI thread. */
    fun start() = activation.start()

    /** Withdraws the binding and finishes native shutdown before process exit. */
    suspend fun shutdown() = activation.shutdown()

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
    val requested = CoreNodeLaunch.identityRequested(System.getProperty("baken.coreNode"), System.getenv("BAKEN_CORE_NODE"))
    val directory = File(System.getProperty("user.home"), ".letta-mobile/core-node")
    val core = if (requested) CoreIdentityProcess(this, keys, directory, signals, runtime()) else null
    try {
        run(core)
    } finally {
        if (core != null) withContext(NonCancellable) { core.shutdown() }
    }
}

/** Stops diagnostics before the host resets its identity and reconfigures its connections. */
fun CoroutineScope.resetCoreIdentity(core: CoreIdentityProcess?, reset: () -> Unit) {
    CoreNodeLaunch.resetIdentity(this, core?.let { it::shutdown }, reset)
}
