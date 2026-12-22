package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.node.managed.ManagedTrialHostLaunch
import ca.oculair.baken.data.node.managed.runManagedTrialHost
import ca.oculair.baken.data.node.info.NodeCoreBinding
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking

/** Never selected by ambient configuration or the production service. */
internal class ManagedTrialCommand : CliktCommand(name = "app-server-managed-trial-v1") {
    override fun run() {
        val request = try {
            readManagedTrialRequest(System.`in`).also {
                requireInstallerPipe(0)
                requireInstallerPipe(1)
            }
        } catch (_: Exception) {
            throw UsageError("Invalid managed trial installer request")
        }
        try {
            runBlocking(Dispatchers.IO) {
                try {
                val launch = ManagedTrialHostLaunch(request.pair.toFile(), request.operation == TrialOperation.REOPEN,
                    request.hostId, request.desktopId, request.library.toFile(), request.child.toFile(), request.entry.toFile())
                runManagedTrialHost(this, launch,
                    exchange = { ticket ->
                        System.out.println(ticket)
                        System.out.flush()
                        val identity = readTrialLine(System.`in`)
                        val signature = readTrialLine(System.`in`)
                        NodeCoreBinding(identity, signature)
                    },
                    awaitStop = {
                        System.out.println("managed-trial-ready-v1")
                        System.out.flush()
                        check(awaitInstallerControl() == "stop")
                    })
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
        } catch (_: Exception) {
            // The installer protocol must not expose tickets, signatures, tokens, or paths through exceptions.
            throw UsageError("Managed trial failed")
        }
    }
}

internal fun requireInstallerPipe(fd: Int) {
    val mode = Files.getAttribute(Path.of("/proc/self/fd/$fd"), "unix:mode") as Int
    require(mode and 0xf000 == 0x1000)
}

// System.in is a native pipe; interrupting its read is not portable. Do not make
// retirement wait for an idle parent to send another line.
private suspend fun awaitInstallerControl(): String {
    val result = kotlinx.coroutines.CompletableDeferred<String>()
    kotlin.concurrent.thread(isDaemon = true, name = "managed-installer-control") {
        runCatching { readTrialLine(System.`in`) }.fold(result::complete, result::completeExceptionally)
    }
    return result.await()
}
