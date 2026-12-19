package ca.oculair.baken.data.runtime.host

import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.runtime.supervisor.RuntimeCrashPolicy
import ca.oculair.baken.data.runtime.supervisor.RuntimeCrashPolicyConfig
import ca.oculair.baken.data.transport.appserver.AppServerDiscovery
import ca.oculair.baken.data.transport.http.JvmHttpClients
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.future.await

/**
 * Runs the App Server as a child process of this JVM (desktop, the Iroh wrapper, appserver-cli).
 * [onSpawned] sees each child as it starts (desktop records it for orphan reaping).
 */
class JvmLocalAppServerLauncher(
    private val onSpawned: (Process) -> Unit = {},
    private val stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
) : LocalAppServerLauncher {
    /** The runtime scan and the spawn block; the host may be acquired from a UI thread (desktop's EDT). */
    override val blockingContext: CoroutineContext = Dispatchers.IO

    override fun start(launch: LocalAppServerLaunch, tokenFile: String, token: String): LocalAppServerProcess {
        val process = try {
            // Owner-only from creation on POSIX and Windows alike, the way the host writes its other secrets.
            IrohSecretKeyStores.writeOwnerOnly(File(tokenFile).absoluteFile.toPath(), token)
            ProcessBuilder(launch.command).apply {
                environment().putAll(launch.environment)
                launch.workingDirectory?.let { directory(File(it)) }
            }.start()
        } catch (e: IOException) {
            throw LocalAppServerStartException("Could not start ${launch.command.firstOrNull()}: ${e.message}", null, e)
        } catch (e: IllegalArgumentException) {
            // No owner-only permission view on the token file's filesystem: refuse rather than write a readable token.
            throw LocalAppServerStartException("Could not write the token for ${launch.command.firstOrNull()}: ${e.message}", null, e)
        }
        onSpawned(process)
        return JvmLocalAppServerProcess(process, stopTimeoutMs)
    }

    companion object {
        const val DEFAULT_STOP_TIMEOUT_MS: Long = 5_000L
    }
}

/**
 * A host for a JVM command-line process that owns one App Server (the wrapper's
 * `--own-app-server`, appserver-cli's `app-server-serve`). It never restarts: the first exit is
 * final, so the caller's own supervisor (systemd) decides what happens next; wait for it with
 * `health.first { it.needsForceRestart }`. [environment] is read for each spawn and set over the
 * inherited environment.
 */
fun ownedLocalAppServerHost(
    lettaCommand: List<String>,
    backendDir: String,
    scope: CoroutineScope,
    environment: () -> Map<String, String> = ::emptyMap,
    logLine: (String) -> Unit,
): LocalAppServerHost = LocalAppServerHost(
    launcher = JvmLocalAppServerLauncher(),
    launch = { LocalAppServerLaunch(command = lettaCommand, backendDir = File(backendDir).absolutePath, environment = environment()) },
    readyz = AppServerDiscovery(JvmHttpClients.create())::readyz,
    scope = scope,
    logLine = logLine,
    policy = RuntimeCrashPolicy(RuntimeCrashPolicyConfig(maxCrashesInWindow = 1)),
)

private class JvmLocalAppServerProcess(
    private val process: Process,
    private val stopTimeoutMs: Long,
) : LocalAppServerChild {
    override val processId: Long?
        get() = try {
            process.pid()
        } catch (_: UnsupportedOperationException) {
            // A JVM without process IDs still serves ordinary requests but cannot prove separate children.
            null
        }

    override val stdout: Flow<String> = process.inputStream.lines()
    override val stderr: Flow<String> = process.errorStream.lines()
    override val isAlive: Boolean get() = process.isAlive

    /**
     * Ends the child when this process exits without stopping it first. Nothing else does: the app
     * quits without closing its runtime host, and a child left running keeps its port and memory
     * until the next launch reaps it (or forever, for a profile that is never launched again).
     */
    private val exitHook = Thread(::killTree, "local-app-server-exit").also(Runtime.getRuntime()::addShutdownHook)

    override suspend fun awaitExit(): Int? = process.onExit().await().exitValue()

    /** Ends the descendants with the root so no node child keeps the port. */
    override fun kill() {
        // Already shutting down: the hook is running (or about to) and removing it is refused.
        try {
            Runtime.getRuntime().removeShutdownHook(exitHook)
        } catch (_: IllegalStateException) {
        }
        killTree()
    }

    private fun killTree() {
        val descendants = process.descendants().toList()
        descendants.filter { it.isAlive }.forEach { it.destroy() }
        if (process.isAlive) process.destroy()
        if (process.isAlive && !process.waitFor(stopTimeoutMs, TimeUnit.MILLISECONDS)) {
            descendants.filter { it.isAlive }.forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(stopTimeoutMs, TimeUnit.MILLISECONDS)
        } else {
            descendants.filter { it.isAlive }.forEach { it.destroyForcibly() }
        }
    }
}

/** The stream's lines until EOF; a pipe closed under the read (the process was destroyed) also ends it. */
private fun InputStream.lines(): Flow<String> = flow {
    bufferedReader().use { reader ->
        while (true) {
            val line = try {
                reader.readLine()
            } catch (_: IOException) {
                null
            } ?: break
            emit(line)
        }
    }
}.flowOn(Dispatchers.IO)
