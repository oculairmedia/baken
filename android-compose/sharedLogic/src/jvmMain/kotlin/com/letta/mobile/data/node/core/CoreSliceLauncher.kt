package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Whether this JVM launch asked for the core slice, and the `baken_core` library it would load.
 * Off unless `-Dbaken.coreSlice=true` or `BAKEN_CORE_SLICE=1`; the library is the one the
 * distribution stages into its app resources (or, under `:desktop:run`, the build's staged copy).
 */
data class CoreSliceLaunch(val requested: Boolean, val library: File?) {
    companion object {
        const val PROPERTY = "baken.coreSlice"
        const val ENV = "BAKEN_CORE_SLICE"

        /** The library's file name on [osName], or null where the core is not built. */
        fun libraryName(osName: String): String? = when {
            osName.startsWith("Windows") -> "baken_core.dll"
            osName.startsWith("Linux") -> "libbaken_core.so"
            else -> null
        }

        /** The launch from a flag [property], a flag [env] value, the app [resourcesDir] and [osName]. */
        fun from(property: String?, env: String?, resourcesDir: String?, osName: String): CoreSliceLaunch {
            val requested = property.isOn() || env.isOn()
            val library = libraryName(osName)?.let { name -> resourcesDir?.let { File(it, name) } }?.takeIf(File::isFile)
            return CoreSliceLaunch(requested, library)
        }

        /** This process's launch. */
        fun fromSystem(): CoreSliceLaunch = from(
            System.getProperty(PROPERTY),
            System.getenv(ENV),
            System.getProperty("compose.application.resources.dir"),
            System.getProperty("os.name").orEmpty(),
        )

        private fun String?.isOn(): Boolean = this != null && (equals("true", ignoreCase = true) || this == "1")
    }
}

/** The diagnostic activation mode for this JVM process. The property takes precedence over the environment. */
object CoreNodeLaunch {
    /** Whether [property] or [env] opts into core identity diagnostics. */
    fun identityRequested(property: String?, env: String?): Boolean =
        (property ?: env)?.trim()?.equals("identity", ignoreCase = true) == true

    /** Whether this process opts into core identity diagnostics. */
    fun identityRequestedFromSystem(): Boolean =
        identityRequested(System.getProperty("baken.coreNode"), System.getenv("BAKEN_CORE_NODE"))
}

/**
 * The JVM end-to-end proof of the Rust core: load `baken_core`, start a core node with the
 * platform's identity ([keys]) and runtime host ([host]), log its node.info and the step timings
 * under [TAG], and stop it. Its store lives in [dataDir], apart from everything else. A platform
 * supplies only those three bindings.
 */
abstract class CoreSliceLauncher {
    /** This node's identity. */
    abstract fun keys(): IrohSecretKeyStore

    /** The runtime host the slice's node is given. */
    abstract fun host(): RuntimeHost

    /** Where the slice keeps its own store. */
    abstract fun dataDir(): File

    /** Runs the slice once from [library]; node events forward from [scope]. */
    suspend fun run(library: File, scope: CoroutineScope): CoreNodeSliceReport {
        System.setProperty(LIBRARY_OVERRIDE, library.absolutePath)
        val config = CoreNodeSliceConfig(dataDir(), NodeClass.DESKTOP, appVersion(), WORKER_THREADS)
        val report = CoreNodeSlice(keys(), host(), ::monotonicMs).run(config, scope)
        log(report.infoLine())
        log(report.timings.line())
        return report
    }

    /** Starts the slice in the caller's [scope] when this launch asked for it; otherwise does nothing. */
    fun startIfRequested(scope: CoroutineScope, launch: CoreSliceLaunch = CoreSliceLaunch.fromSystem()) {
        if (!launch.requested) return
        val library = launch.library ?: return log("baken_core is not in this distribution's resources; skipped")
        scope.launch(Dispatchers.IO) {
            try {
                run(library, this)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnsatisfiedLinkError) {
                log("failed to load $library: $e")
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                log("failed: $e")
            }
        }
    }

    companion object {
        /** The tag every slice line carries. */
        const val TAG = "BakenCoreSlice"
        private const val LIBRARY_OVERRIDE = "uniffi.component.baken_core.libraryOverride"
        private const val WORKER_THREADS = 4u
        private const val NANOS_PER_MS = 1_000_000L

        private fun appVersion(): String = System.getProperty("jpackage.app-version") ?: "dev"

        private fun monotonicMs(): Long = System.nanoTime() / NANOS_PER_MS

        private fun log(line: String) {
            System.err.println("[$TAG] $line")
            Telemetry.event(TAG, "slice", "line" attr line)
        }
    }
}
