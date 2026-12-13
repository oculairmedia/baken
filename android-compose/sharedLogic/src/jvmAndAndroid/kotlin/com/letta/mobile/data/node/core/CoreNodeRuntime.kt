package com.letta.mobile.data.node.core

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
    appServer: LocalAppServerHost,
    private val launchBackendDir: () -> File,
    turns: AppServerTurnLedger,
    info: () -> RuntimeInfo,
) {
    /** The core's runtime host. */
    val host: RuntimeHost = LocalAppServerRuntimeHost(
        appServer = appServer,
        runtimeInfo = info,
        launchBackendDir = launchBackendDir,
        turns = TrackedRuntimeTurnControl(turns),
    )

    /**
     * The backend directory a core node starts with: the App Server's now. A later change applies
     * at the next node start; until then the host refuses to start agents on the stale directory.
     */
    fun backendDir(): File = launchBackendDir()
}
