package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.claimCoreLibrary
import ca.oculair.baken.data.node.core.device.DevicePins
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

/**
 * Starts the opt-in Windows joined owner. Null configuration has no side effects. The owner-only
 * properties file supplies shellPin, corePin, genesis, ticket, coreAddress and gatewayFile; its
 * parent holds the joined root. The gateway file has URL and key on separate lines, owner-only.
 * Optional profilesFile names model-profiles.json beside model-profile-bindings.json.
 * Close the returned handle before ordinary app shutdown; the wait is bounded.
 */
public fun startJoinedDesktopOwner(
    applicationScope: CoroutineScope,
    config: File?,
    runtime: () -> Pair<File, File>?,
    library: () -> File?,
    log: (String) -> Unit,
): AutoCloseable? {
    if (config == null) return null
    return launchJoinedOwner(applicationScope, log) { register ->
        val installation = runtime()
        val core = library()
        if (installation == null || core == null) {
            log("refused: bundled runtime or core library missing")
            return@launchJoinedOwner
        }
        startConfigured(config, installation, core, log, register)
    }
}

private suspend fun CoroutineScope.startConfigured(
    config: File, installation: Pair<File, File>, library: File, log: (String) -> Unit,
    register: (suspend () -> Unit) -> Unit,
) {
    if (!attempt(log, "core library override differs") { claimCoreLibrary(library) }) return
    val settings = attemptValue(log, "invalid private configuration") { readSettings(config.toPath()) } ?: return
    val owner = openOwner(settings, log) ?: return
    register(owner::close)
    runCatching {
        val (node, entry) = installation
        owner.configure(settings.gateway, settings.profiles)
        owner.start(this, node, entry, library)
    }.onFailure { owner.close() }.getOrThrow()
}

internal fun launchJoinedOwner(
    applicationScope: CoroutineScope,
    log: (String) -> Unit,
    setup: suspend CoroutineScope.((suspend () -> Unit) -> Unit) -> Unit,
): AutoCloseable {
    val report: (String) -> Unit = { runCatching { log(it) }; Unit }
    val job = SupervisorJob(applicationScope.coroutineContext[Job])
    val handler = CoroutineExceptionHandler { _, _ -> report("refused: joined background failure") }
    val context = job + Dispatchers.IO + handler
    val scope = applicationScope + context
    var stop: suspend () -> Unit = {}
    val startup = applicationScope.launch(context) { setup(scope) { stop = it } }
    val handle = JoinedShutdown(report) {
        try {
            startup.cancelAndJoin()
            stop()
        } finally {
            job.cancelAndJoin()
        }
    }
    return closeJoinedOwnerOnShutdown(handle)
}

private class JoinedShutdown(log: (String) -> Unit, stop: suspend () -> Unit) : AutoCloseable {
    private val report = log
    private val cleanup = FutureTask { runBlocking { stop() } }
    private val thread = Thread(cleanup, "joined-owner-close").apply { isDaemon = true }

    @Synchronized
    override fun close() {
        if (thread.state == Thread.State.NEW) thread.start()
        runCatching { cleanup.get(15, TimeUnit.SECONDS) }.onFailure {
            val reason = when (it) {
                is java.util.concurrent.TimeoutException -> "shutdown deadline exceeded"
                is java.util.concurrent.ExecutionException -> (it.cause as? LocalJoinFailure)?.message ?: "shutdown failed"
                else -> "shutdown interrupted"
            }
            report("refused: $reason")
        }
    }
}

private class OwnerSettings(
    val home: Path, val server: JoinedServer, val gateway: List<String>, val profiles: JoinedProfiles?,
)

private fun readSettings(file: Path): OwnerSettings {
    val path = file.toAbsolutePath().normalize()
    verifyJoinedInput(path)
    val properties = Properties().apply { Files.newBufferedReader(path).use(::load) }
    fun setting(name: String) = checkNotNull(properties.getProperty(name))
    val pins = DevicePins(setting("shellPin"), setting("corePin"))
    val server = JoinedServer(pins, setting("genesis"), setting("ticket"), setting("coreAddress"))
    val gateway = path.parent.resolve(setting("gatewayFile")).normalize()
    verifyJoinedInput(gateway)
    val profiles = properties.getProperty("profilesFile")?.let { readJoinedProfiles(path.parent.resolve(it).normalize()) }
    return OwnerSettings(path.parent, server, Files.readAllLines(gateway), profiles)
}

private fun openOwner(settings: OwnerSettings, log: (String) -> Unit) = runCatching {
    JoinedOwner.open(settings.home, settings.server, log)
}.getOrElse {
    if (it !is Exception || it is kotlinx.coroutines.CancellationException) throw it
    val reason = if (it.message == "Joined root is already locked") "joined root is already locked" else "joined root unavailable"
    log("refused: $reason")
    null
}

private inline fun attempt(log: (String) -> Unit, reason: String, block: () -> Unit): Boolean =
    attemptValue(log, reason) { block(); true } ?: false

private inline fun <T> attemptValue(log: (String) -> Unit, reason: String, block: () -> T): T? =
    runCatching(block).getOrElse {
        if (it !is Exception || it is kotlinx.coroutines.CancellationException) throw it
        log("refused: $reason")
        null
    }

/** The window loop may not return when shutdown starts outside Compose. */
internal fun closeJoinedOwnerOnShutdown(owner: AutoCloseable): AutoCloseable {
    val closeOnce = JoinedOwnerShutdown(owner)
    val runtime = Runtime.getRuntime()
    val hook = Thread(closeOnce, "joined-desktop-shutdown")
    runCatching { runtime.addShutdownHook(hook) }.onFailure { closeOnce.run() }
    return AutoCloseable {
        // Keep the hook registered until normal close completes.
        try {
            closeOnce.run()
        } finally {
            runCatching { runtime.removeShutdownHook(hook) }
        }
    }
}

internal class JoinedOwnerShutdown(private val owner: AutoCloseable) : Runnable {
    private var closed = false

    @Synchronized
    override fun run() {
        if (closed) return
        closed = true
        owner.close()
    }
}
