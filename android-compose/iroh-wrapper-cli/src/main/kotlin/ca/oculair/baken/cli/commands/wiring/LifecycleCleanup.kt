package ca.oculair.baken.cli.commands.wiring

import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.node.NodeAppServerConnection
import ca.oculair.baken.data.node.NodeComposition
import ca.oculair.baken.cli.commands.runtime.WrapperHostResources
import ca.oculair.baken.cli.commands.runtime.announceNearby
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.system.exitProcess

/**
 * Runs [action] with one cleanup that happens exactly once, whether [action] returns,
 * fails or the process is stopped by a shutdown signal:
 *
 * - A shutdown hook fires the cleanup for a SIGTERM/Ctrl+C stop;
 * - a failure prints the cause, deregisters the hook, fires the cleanup, and exits the process with
 *   status 1, so a broken host never lingers half-serving;
 * - every other exit deregisters the hook and fires the cleanup too.
 *
 * A cancellation is rethrown untouched: a cancelled host is not a broken one; the cleanup
 * still runs. It lives here rather than in `AppServerServeIrohCommand` to keep that command within
 * its size limits, and is a top-level function so a test can drive it with its own hook and exit
 * seams.
 */
internal suspend fun <T> runWithLifecycleCleanup(
    cleanup: suspend () -> Unit,
    process: ProcessHooks = ProcessHooks(),
    action: suspend () -> T,
): T {
    val cleanupRan = java.util.concurrent.atomic.AtomicBoolean(false)
    suspend fun executeCleanup() {
        if (!cleanupRan.compareAndSet(false, true)) return
        cleanup()
    }

    val shutdownHook = Thread {
        runBlocking {
            executeCleanup()
        }
    }
    process.register(shutdownHook)

    try {
        return action()
    } catch (expectedCancellation: kotlinx.coroutines.CancellationException) {
        throw expectedCancellation
    } catch (@Suppress("TooGenericExceptionCaught") expectedFailure: Exception) {
        // Whatever a broken host threw is the operator's only clue; name it, then leave.
        System.err.println("[iroh-app-server] Error: ${expectedFailure.javaClass.name}: ${expectedFailure.message}")
        withContext(NonCancellable) {
            process.deregister(shutdownHook)
            executeCleanup()
        }
        process.exit(1)
    } finally {
        withContext(NonCancellable) {
            process.deregister(shutdownHook)
            executeCleanup()
        }
    }
}

/**
 * Starts the tools socket and accepts connections, then says the host is ready. The last step of a
 * serving host, kept beside [runWithLifecycleCleanup] so `AppServerServeIrohCommand` is not one
 * function longer than it needs to be; it announces this host nearby as [WrapperHostResources]
 * always did.
 */
internal suspend fun WrapperHostResources.serveHost(
    node: NodeComposition,
    endpoint: IrohNodeEndpoint,
    connection: NodeAppServerConnection,
    pairingService: IrohPairingService?,
) {
    node.start(endpoint, connection)
    announceNearby(endpoint, pairingService != null)
    println("[iroh-app-server] Listening on Iroh... (Ctrl+C to stop)")
}

/** What [runWithLifecycleCleanup] does to the process; a test gives its own. */
internal class ProcessHooks(
    val register: (Thread) -> Unit = { Runtime.getRuntime().addShutdownHook(it) },
    val deregister: (Thread) -> Unit = { runCatching { Runtime.getRuntime().removeShutdownHook(it) } },
    val exit: (Int) -> Nothing = { exitProcess(it) },
)
