package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.claimCoreLibrary
import ca.oculair.baken.data.node.core.device.DevicePins
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

/**
 * Starts the opt-in Windows joined owner. Null configuration has no side effects. The owner-only
 * properties file supplies shellPin, corePin, genesis, ticket, coreAddress and gatewayFile; its
 * parent holds the joined root. The gateway file has URL and key on separate lines, owner-only.
 * Close the returned handle before ordinary app shutdown; the wait is bounded.
 */
public suspend fun startJoinedDesktopOwner(
    scope: CoroutineScope,
    config: File?,
    node: File?,
    entry: File?,
    library: File?,
    log: (String) -> Unit,
): AutoCloseable? {
    if (config == null) return null
    if (node == null || entry == null || library == null) {
        log("refused: bundled runtime or core library missing")
        return null
    }
    return startConfigured(scope, config, node, entry, library, log)
}

private suspend fun startConfigured(
    scope: CoroutineScope, config: File, node: File, entry: File, library: File, log: (String) -> Unit,
): AutoCloseable? {
    if (!attempt(log, "core library override differs") { claimCoreLibrary(library) }) return null
    val settings = attemptValue(log, "invalid private configuration") { readSettings(config.toPath()) } ?: return null
    val owner = openOwner(settings, log) ?: return null
    val started = attempt(log, "joined runtime setup failed") {
        val bindings = owner.configure(scope, entry, settings.gateway)
        owner.start(scope, node, entry, bindings, library)
    }
    val handle = JoinedShutdown(owner, log)
    return handle.takeIf { started }.also { if (it == null) handle.close() }
}

private class JoinedShutdown(private val owner: JoinedOwner, private val log: (String) -> Unit) : AutoCloseable {
    private val cleanup = FutureTask { runBlocking { owner.close() } }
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
            log("refused: $reason")
        }
    }
}

private class OwnerSettings(val home: Path, val server: JoinedServer, val gateway: List<String>)

private fun readSettings(file: Path): OwnerSettings {
    val path = file.toAbsolutePath().normalize()
    verifyJoinedInput(path)
    val properties = Properties().apply { Files.newBufferedReader(path).use(::load) }
    fun setting(name: String) = checkNotNull(properties.getProperty(name))
    val pins = DevicePins(setting("shellPin"), setting("corePin"))
    val server = JoinedServer(pins, setting("genesis"), setting("ticket"), setting("coreAddress"))
    val gateway = path.parent.resolve(setting("gatewayFile")).normalize()
    verifyJoinedInput(gateway)
    return OwnerSettings(path.parent, server, Files.readAllLines(gateway))
}

private fun openOwner(settings: OwnerSettings, log: (String) -> Unit) = runCatching {
    JoinedOwner.open(settings.home, settings.server, log)
}.getOrElse {
    if (it !is Exception || it is CancellationException) throw it
    val reason = if (it.message == "Joined root is already locked") "joined root is already locked" else "joined root unavailable"
    log("refused: $reason")
    null
}

private inline fun attempt(log: (String) -> Unit, reason: String, block: () -> Unit): Boolean =
    attemptValue(log, reason) { block(); true } ?: false

private inline fun <T> attemptValue(log: (String) -> Unit, reason: String, block: () -> T): T? =
    runCatching(block).getOrElse {
        if (it !is Exception || it is CancellationException) throw it
        log("refused: $reason")
        null
    }
