package ca.oculair.baken.data.node

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.data.node.core.shell.CoreCatalogShell
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The catalog shell this host serves shell state and pins from (catalog-v1 §6.5): the running core's, when that
 * core is the shell's only writer (the constellation's genesis node), which [catalog] learns by having it create
 * (or find) the shell once per core. Null without a running core, or when the core is another member: the host
 * then serves its own files, as a host without a core does.
 */
internal class CatalogShellWriter(private val running: () -> CoreNodeHandle?) {
    private val lock = Mutex()

    /** The core last asked, and whether it writes the shell; a core that could not tell yet is not kept. */
    private var known: Pair<CoreNodeHandle, Boolean>? = null

    suspend fun catalog(): CoreCatalogShell? {
        val core = running()?.takeIf { it.isRunning } ?: return null
        val writer = lock.withLock {
            known?.takeIf { it.first === core }?.second ?: isWriter(core)?.also { known = core to it } ?: false
        }
        return core.catalogShell.takeIf { writer }
    }

    /** Whether [core] writes the shell; null when it cannot tell yet (no catalog root), so the next request asks again. */
    private suspend fun isWriter(core: CoreNodeHandle): Boolean? = try {
        core.catalogShell.create()
        true
    } catch (_: CoreException.Refused) {
        Telemetry.event(TAG, "shell.not_writer")
        false
    } catch (unavailable: CoreException) {
        Telemetry.event(TAG, "shell.unavailable", "class" attr unavailable::class.simpleName, level = Telemetry.Level.WARN)
        null
    }

    private companion object {
        const val TAG = "CatalogShell"
    }
}
