package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.NodeBindings
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import java.io.File

/**
 * The runtime under a core node that executes agents (runtime-host-v1 RH-1): a
 * [LocalAppServerRuntimeHost] over the platform's [appServer], whose turns are tracked through
 * [TrackedRuntimeTurnControl] over the process's [turns], on the backend directory that App Server
 * runs on ([launchBackendDir]). A platform supplies only those and what it knows about its
 * letta-code ([info]); the core takes the backend lock itself when the node starts (RH-2). A light
 * node runs [NoRuntimeHost] instead.
 */
class CoreNodeRuntime(
    private val appServer: LocalAppServerHost,
    private val launchBackendDir: () -> File,
    private val turns: AppServerTurnLedger,
    info: () -> RuntimeInfo,
) {
    /** Read the launch files when the node starts, off the UI thread. */
    internal var localBindings: (() -> NodeBindings)? = null

    /** The core's runtime host. */
    val host: RuntimeHost = LocalAppServerRuntimeHost(
        appServer = appServer,
        runtimeInfo = info,
        launchBackendDir = launchBackendDir,
        turns = TrackedRuntimeTurnControl(turns),
    )

    /**
     * The live process owns its directory until it exits. Preferences describe only the next launch.
     */
    fun backendDir(): File = appServer.runningLaunch?.backendDir?.let { File(it) } ?: launchBackendDir()

    internal fun bindPlacement(gate: CorePlacementGate) {
        val registry = turns as? TurnLedgerRegistry ?: return
        gate.turnRegistry = registry
        registry.placement = gate
    }
}
