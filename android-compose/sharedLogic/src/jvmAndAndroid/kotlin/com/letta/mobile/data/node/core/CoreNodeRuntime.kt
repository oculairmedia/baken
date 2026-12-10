package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.data.node.info.RuntimePatchStatusFileSource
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
    info: CoreRuntimeInfo,
) {
    /** The core's runtime host. */
    val host: RuntimeHost = LocalAppServerRuntimeHost(
        appServer = appServer,
        runtimeInfo = info::current,
        launchBackendDir = launchBackendDir,
        turns = TrackedRuntimeTurnControl(turns),
    )

    /**
     * The backend directory a core node starts with: the App Server's now. A later change applies
     * at the next node start; until then the host refuses to start agents on the stale directory.
     */
    fun backendDir(): File = launchBackendDir()
}

/**
 * What a platform binds for its core node's runtime: its [appServer], the [turns] its chat runs
 * there, the App Server's [backendDir], the installed letta-code ([lettaEntryPoint]) and the
 * environment the App Server is launched with ([launchEnvironment]). [info] reads the installed
 * package's version, the patch boot summary shipped beside the entry point (`lcp-patches.status`)
 * and the profiles that environment binds (runtime-host-v1 RH-9); [create] builds the runtime.
 */
abstract class CoreNodeRuntimeBindings {
    /** The platform's App Server. */
    abstract val appServer: LocalAppServerHost

    /** The turns the platform runs on [appServer]. */
    abstract val turns: AppServerTurnLedger

    /** The backend directory [appServer] runs on now. */
    abstract fun backendDir(): File

    /** letta-code's entry point (`.../@letta-ai/letta-code/letta.js`), or null when none is installed. */
    abstract fun lettaEntryPoint(): File?

    /** The environment [appServer] is launched with. */
    abstract fun launchEnvironment(): Map<String, String>

    /** The installed package directory, located once: an installation does not change under a running app. */
    private val packageDir: File? by lazy { lettaEntryPoint()?.parentFile }

    private val version: String? by lazy { packageDir?.let { CoreRuntimeInfo.packageVersion(File(it, PACKAGE_JSON)) } }

    /** What the installed letta-code reports to a core node. */
    val info: CoreRuntimeInfo = CoreRuntimeInfo(
        lettaCodeVersion = { version },
        patches = RuntimePatchStatusFileSource { packageDir?.let { File(it, PATCH_STATUS) }?.takeIf(File::isFile)?.readText() },
        models = { RuntimeModelProfiles.runnable(launchEnvironment()) },
    )

    /** A runtime for one core node. */
    fun create(): CoreNodeRuntime = CoreNodeRuntime(appServer, ::backendDir, turns, info)

    private companion object {
        const val PACKAGE_JSON = "package.json"
        const val PATCH_STATUS = "lcp-patches.status"
    }
}
