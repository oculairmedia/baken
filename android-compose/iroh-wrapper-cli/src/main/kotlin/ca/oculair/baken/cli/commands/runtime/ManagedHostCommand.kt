package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.node.managed.ManagedHostBind
import ca.oculair.baken.data.node.managed.ManagedHostSettings
import ca.oculair.baken.data.node.managed.runManagedHost
import ca.oculair.baken.util.Telemetry
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import java.io.File
import java.io.InputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking

internal class ManagedHostCommand : CliktCommand(name = "app-server-managed-host") {
    private val dir by option("--dir").required()
    private val mode by option("--mode").choice("provision", "reopen").required()
    private val library by option("--library").required()
    private val node by option("--node").required()
    private val entry by option("--entry").required()

    private val relay by option("--relay", help = "Allow relay fallback").flag()
    private val bind by option("--bind")
    private val shellPort by option("--shell-port").int()
    private val corePort by option("--core-port").int()

    override fun help(context: Context) = "Run a managed test server with private input and output pipes."

    override fun run() {
        val console = Telemetry.logcatEnabled
        val previous = console.get()
        console.set(false)
        try {
            val address = bind
            val shell = shellPort
            val core = corePort
            val binding = if (address == null && shell == null && core == null) null
                else ManagedHostBind(requireNotNull(address), requireNotNull(shell), requireNotNull(core))
            requireInstallerPipe(0)
            requireInstallerPipe(1)
            runBlocking(Dispatchers.IO) {
                try {
                    val settings = ManagedHostSettings(File(dir), mode == "reopen", File(library), File(node), File(entry), binding, relay)
                    runManagedHost(this, settings) { answer ->
                        runManagedHostPipe(
                            System.`in`, { System.out.println(it); System.out.flush() },
                            stop = { answer("stop") }, answer = answer,
                        )
                    }
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
        } catch (_: Exception) {
            throw UsageError("Managed test server failed")
        } finally {
            console.set(previous)
        }
    }
}

internal suspend fun runManagedHostPipe(
    input: InputStream,
    write: (String) -> Unit,
    stop: suspend () -> String = { "ok" },
    answer: suspend (String) -> String,
) {
    while (true) {
        val next = CompletableDeferred<String?>()
        thread(isDaemon = true, name = "managed-host-control") {
            runCatching { readManagedHostLine(input) }.fold(next::complete, next::completeExceptionally)
        }
        val line = next.await() ?: return
        if (line == "stop") {
            write(stop())
            return
        }
        write(answer(line))
    }
}

private fun readManagedHostLine(input: InputStream): String? {
    val line = StringBuilder()
    var invalid = false
    while (true) {
        val byte = input.read()
        if (byte == -1) return null
        if (byte == '\n'.code) return if (invalid) "" else line.toString()
        if (byte !in 32..126 || line.length >= 1024) invalid = true
        if (!invalid) line.append(byte.toChar())
    }
}
