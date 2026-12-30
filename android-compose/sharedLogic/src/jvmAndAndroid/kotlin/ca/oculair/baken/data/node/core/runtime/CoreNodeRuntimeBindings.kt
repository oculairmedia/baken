package ca.oculair.baken.data.node.core.runtime

import ca.oculair.baken.core.ffi.ModelProfileBinding
import ca.oculair.baken.core.ffi.NodeBindings
import ca.oculair.baken.data.node.core.AppServerTurnLedger
import ca.oculair.baken.data.node.core.CoreNodeRuntime
import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a platform binds for its core node's runtime: its [appServer], the [turns] its chat runs
 * there, the App Server's [backendDir], the installed letta-code ([lettaEntryPoint]) and the
 * environment the App Server is launched with ([launchEnvironment]). [info] reads the installed
 * package's version, the boot summary at [patchStatusFile] (`lcp-patches.status`)
 * and the profiles that environment binds (runtime-host-v1 RH-9); [create] builds the runtime.
 */
abstract class CoreNodeRuntimeBindings {
    /** Supplied only by the isolated JVM trial, before create or spawn. */
    internal var scratch: ScratchWriter? = null
        private set

    private var joinedProfiles: Map<String, String>? = null

    internal fun reserve(writer: ScratchWriter, profiles: Map<String, String>? = null) {
        check(scratch == null && appServer.runningLaunch == null && turns is TurnLedgerRegistry)
        writer.verifyBackend(backendDir())
        scratch = writer
        joinedProfiles = profiles?.toMap()
    }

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

    /**
     * Where this host writes the profile files its App Server reads (runtime-host-v1 RH-12a). Null, the
     * default, writes none and leaves the App Server on the files its launch environment names.
     */
    protected open fun runtimeProfileDirectory(): File? = null

    private fun <T> fromLaunch(read: (Map<String, String>, (String) -> JsonObject?) -> T): T {
        joinedProfiles?.let { return read(it) { path -> smallJsonObject(File(path)) } }
        val running = appServer.runningLaunch
        val directory = if (running == null) launchWorkingDirectory() else running.workingDirectory?.let { File(it) }
        val environment = if (running == null) launchEnvironment() else System.getenv() + running.environment
        return read(environment) { path -> readProfileFile(directory, path) }
    }

    private fun availableProfiles() = fromLaunch(RuntimeModelProfiles::handles)

    private fun profileNames() = fromLaunch { environment, read ->
        val catalog = environment[RuntimeModelProfiles.CATALOG_ENV]?.takeIf(String::isNotBlank)?.let(read)
        catalog.orEmpty().mapNotNull { (id, entry) ->
            val name = (entry as? JsonObject)?.get("name") as? JsonPrimitive
            name?.takeIf { it.isString }?.let { "profile/$id" to it.content }
        }.toMap()
    }

    /**
     * The variables an App Server spawn needs so letta-code's profile mod resolves exactly this node's
     * model-profile bindings (runtime-host-v1 RH-12a). The bindings and the catalog they are bound in
     * come from the files [launchEnvironment] names, the same snapshot the node's bindings come from;
     * they are written into [runtimeProfileDirectory] as handles and catalog fields only, and the
     * result names those copies. A failed write names no file, so no profile resolves rather than a
     * stale one. Empty when the host writes no files.
     */
    fun profileLaunchEnvironment(): Map<String, String> {
        // The joined writer can restart. Its immutable profile files do not consume
        // the single-use scratch App Server launch token.
        joinedProfiles?.let { return it + checkNotNull(scratch).joinedChildEnvironment(backendDir()) }
        val child = scratch?.childEnvironment(backendDir()).orEmpty()
        return child + profileFiles()
    }

    private fun profileFiles(): Map<String, String> {
        val directory = runtimeProfileDirectory() ?: return emptyMap()
        val environment = launchEnvironment()
        val workingDirectory = launchWorkingDirectory()
        val read = { path: String -> readProfileFile(workingDirectory, path) }
        val profiles = RuntimeModelProfiles.handles(environment, read).map { (profile, handle) -> ModelProfileBinding(profile, handle) }
        val catalog = environment[RuntimeModelProfiles.CATALOG_ENV]?.takeIf(String::isNotBlank)?.let(read)
        return try {
            RuntimeProfileFiles.write(directory, profiles, catalog)
        } catch (_: IOException) {
            RuntimeProfileFiles.NONE
        }
    }

    private fun readProfileFile(directory: File?, path: String) = smallJsonObject(directory?.resolve(path) ?: File(path))

    /** The installed package directory, located once: an installation does not change under a running app. */
    private val packageDir: File? by lazy { lettaEntryPoint()?.parentFile }

    private val version: String? by lazy { packageDir?.let { CoreRuntimeInfo.packageVersion(File(it, PACKAGE_JSON)) } }

    /** Boot summary shipped with the package, or the status file written by the host's loader. */
    protected open fun patchStatusFile(): File? = packageDir?.let { File(it, PATCH_STATUS) }

    internal open val runtimeVersion: String? get() = version

    internal open val runtimePatchSummary: String? get() = patchStatusFile()?.takeIf(File::isFile)?.readText()

    /** What the installed letta-code reports to a core node. */
    val info: CoreRuntimeInfo = CoreRuntimeInfo(
        lettaCodeVersion = { runtimeVersion },
        patches = RuntimePatchStatusFileSource { runtimePatchSummary },
        models = { availableProfiles().keys.toList() },
    )

    /** A runtime for one core node. */
    fun create(): CoreNodeRuntime = CoreNodeRuntime(appServer, ::backendDir, turns, info::current).also { runtime ->
        scratch?.bind(backendDir(), runtime.cronFence)
        runtime.scratch = scratch
        runtime.profileNames = ::profileNames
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
