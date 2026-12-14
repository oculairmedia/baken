package com.letta.mobile.data.node.core.runtime

import com.letta.mobile.core.ffi.ModelProfileBinding
import com.letta.mobile.core.ffi.NodeBindings
import com.letta.mobile.data.node.core.AppServerTurnLedger
import com.letta.mobile.data.node.core.CoreNodeRuntime
import com.letta.mobile.data.node.info.RuntimePatchStatusFileSource
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import java.io.File

/**
 * What a platform binds for its core node's runtime: its [appServer], the [turns] its chat runs
 * there, the App Server's [backendDir], the installed letta-code ([lettaEntryPoint]) and the
 * environment the App Server is launched with ([launchEnvironment]). [info] reads the installed
 * package's version, the boot summary at [patchStatusFile] (`lcp-patches.status`)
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

    /** Working directory for a launch before the first process is running. Null inherits the host directory. */
    protected open fun launchWorkingDirectory(): File? = null

    private fun availableProfiles(): Map<String, String> {
        val running = appServer.runningLaunch
        val directory = if (running == null) launchWorkingDirectory() else running.workingDirectory?.let { File(it) }
        val environment = if (running == null) launchEnvironment() else System.getenv() + running.environment
        return RuntimeModelProfiles.handles(environment) { path ->
            smallJsonObject(directory?.resolve(path) ?: File(path))
        }
    }

    /** The installed package directory, located once: an installation does not change under a running app. */
    private val packageDir: File? by lazy { lettaEntryPoint()?.parentFile }

    private val version: String? by lazy { packageDir?.let { CoreRuntimeInfo.packageVersion(File(it, PACKAGE_JSON)) } }

    /** Boot summary shipped with the package, or the status file written by the host's loader. */
    protected open fun patchStatusFile(): File? = packageDir?.let { File(it, PATCH_STATUS) }

    /** What the installed letta-code reports to a core node. */
    val info: CoreRuntimeInfo = CoreRuntimeInfo(
        lettaCodeVersion = { version },
        patches = RuntimePatchStatusFileSource { patchStatusFile()?.takeIf(File::isFile)?.readText() },
        models = { availableProfiles().keys.toList() },
    )

    /** A runtime for one core node. */
    fun create(): CoreNodeRuntime = CoreNodeRuntime(appServer, ::backendDir, turns, info::current).also { runtime ->
        runtime.localBindings = {
            val profiles = availableProfiles().map { (profile, handle) -> ModelProfileBinding(profile, handle) }
            NodeBindings(profiles, emptyList(), null)
        }
    }

    private companion object {
        const val PACKAGE_JSON = "package.json"
        const val PATCH_STATUS = "lcp-patches.status"
    }
}
