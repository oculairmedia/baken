package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnConnection
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeUnit

internal class JoinedNode(
    private val root: JoinedRoot,
    private val node: File,
    private val entry: File,
    private val turnTimeoutMs: Long = 300_000,
    private val scanClockNanos: () -> Long = System::nanoTime,
    private val deleteToken: (Path) -> Unit = { Files.deleteIfExists(it) },
) {
    fun start(environment: Map<String, String>, registry: TurnLedgerRegistry, timeoutMs: Long = 30_000): JoinedChild {
        val port = ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", 0))
            it.localPort
        }
        val token = java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID()
        val file = root.createToken(token)
        return runCatching {
            val args = listOf(entry.absolutePath, "server", "--backend", "local", "--listen", "ws://127.0.0.1:$port",
                "--ws-auth", "capability-token", "--ws-token-file", file.toString())
            val job = WindowsWriterJob.start(node.toPath(), args, root.home, environment + isolated())
            runCatching { attach(job, port, token, registry, timeoutMs) }.onFailure { job.close() }.getOrThrow()
        }.onFailure { failure ->
            runCatching { deleteToken(file) }.exceptionOrNull()?.let(failure::addSuppressed)
        }.getOrThrow().also {
            try {
                deleteToken(file)
            } catch (_: IOException) {
                // The token remains private. Return ownership so shutdown still stops the job.
                System.err.println("Joined App Server token file could not be removed")
            } catch (_: SecurityException) {
                System.err.println("Joined App Server token file could not be removed")
            }
        }
    }

    private fun isolated(): Map<String, String> {
        val home = root.home.toString()
        return mapOf(
            "SystemRoot" to System.getenv("SystemRoot"), "HOME" to home, "USERPROFILE" to home,
            "APPDATA" to home, "LOCALAPPDATA" to home, "TEMP" to root.temp.toString(), "TMP" to root.temp.toString(),
            "LETTA_CONFIG_DIR" to root.home.resolve(".letta").toString(), "DISABLE_AUTOUPDATER" to "1",
            "LETTA_LOCAL_BACKEND_EXPERIMENTAL" to "1", "LETTA_LOCAL_BACKEND_DIR" to root.backend.toString(),
        ) + windowsTools()
    }

    private fun attach(job: WindowsWriterJob, port: Int, token: String, registry: TurnLedgerRegistry, timeoutMs: Long): JoinedChild {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        // The default offers h2c with an Upgrade header, which Node hands to its WebSocket handler:
        // /readyz would never answer 200.
        val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY).build()
        waitReady(client, job, port, deadline)
        val uri = URI("ws://127.0.0.1:$port/ws")
        val activity = JoinedActivity(root.backend, client, uri, token, job::alive, scanClockNanos)
        val turns = JoinedTurnConnection(turnTimeoutMs, root.holderRecords) { listener ->
            client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $token").buildAsync(uri, listener)
        }
        val watch = runCatching {
            activity.start(deadline)
            registry.watchChild { activity.busy(it.value) }
        }.onFailure { activity.close() }.getOrThrow()
        return object : JoinedChild {
            override val isAlive get() = job.alive()
            override val holderTurns = root.holderTurns
            override suspend fun runTurn(request: HolderTurnFrame.Request, accepted: suspend () -> Unit) =
                turns.run(request, accepted) { it.replace(token, "[redacted]") }

            override fun close() {
                try {
                    job.close()
                } finally {
                    activity.close()
                    watch.close()
                }
            }
        }
    }
}

private const val HTTP_OK = 200

private fun waitReady(client: HttpClient, job: WindowsWriterJob, port: Int, deadline: Long) {
    val uri = URI("http://127.0.0.1:$port/readyz")
    while (job.alive() && System.nanoTime() < deadline) {
        val remaining = Duration.ofNanos((deadline - System.nanoTime()).coerceAtLeast(1))
        val request = HttpRequest.newBuilder(uri).timeout(remaining).build()
        if (runCatching { client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() }.getOrNull() == HTTP_OK) return
        Thread.sleep(50)
    }
    error("Joined App Server exited or missed its readiness deadline")
}

private fun windowsTools(): Map<String, String> {
    val system = File(checkNotNull(System.getenv("SystemRoot")), "System32")
    val shell = system.resolve("cmd.exe")
    check(shell.isFile) { "Windows shell unavailable: install cmd.exe" }
    val candidates = listOfNotNull(
        System.getenv("ProgramFiles")?.let { File(it, "Git/cmd") },
        System.getenv("LOCALAPPDATA")?.let { File(it, "Programs/Git/cmd") },
    ) + System.getenv("PATH").orEmpty().split(';').map(::File)
    val git = checkNotNull(candidates.firstOrNull { it.isAbsolute && it.resolve("git.exe").isFile }) {
        "Git for Windows is required before starting the joined runtime"
    }
    return mapOf("PATH" to "$system;$git", "ComSpec" to shell.path, "PATHEXT" to ".COM;.EXE;.BAT;.CMD")
}
