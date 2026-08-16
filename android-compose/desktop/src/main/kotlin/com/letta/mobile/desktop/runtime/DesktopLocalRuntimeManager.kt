package com.letta.mobile.desktop.runtime

import java.io.BufferedReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal interface DesktopRuntimeProcessHandle {
    val isAlive: Boolean
    fun destroy()
    fun destroyForcibly()
}

internal interface DesktopRuntimeProcess : DesktopRuntimeProcessHandle {
    val stdout: BufferedReader
    val stderr: BufferedReader
    val descendants: List<DesktopRuntimeProcessHandle>
    val exitCodeOrNull: Int?
    fun waitFor(timeoutMs: Long): Boolean
}

internal fun interface DesktopRuntimeProcessLauncher {
    fun launch(command: List<String>, environment: Map<String, String>): DesktopRuntimeProcess
}

internal class DesktopLocalRuntimeManager(
    private val installationProvider: () -> DesktopLettaCodeInstallation?,
    private val backendDirectory: () -> java.io.File,
    private val processLauncher: DesktopRuntimeProcessLauncher,
    private val logLine: (String) -> Unit,
    private val readyTimeoutMs: Long = 30_000L,
    private val stopTimeoutMs: Long = 5_000L,
) : AutoCloseable {
    private var child: DesktopRuntimeProcess? = null
    private var childUrl: String? = null

    @Synchronized
    fun ensureStarted(): String {
        runningChildUrl()?.let { return it }
        close()

        val startup = launchRuntime()
        child = startup.process
        return try {
            awaitListenUrl(startup).also { childUrl = it }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    @Synchronized
    override fun close() {
        val process = child ?: return
        child = null
        childUrl = null
        stop(process)
    }

    private fun runningChildUrl(): String? =
        childUrl?.takeIf { child?.isAlive == true }

    private fun launchRuntime(): RuntimeStartup {
        val installation = installationProvider()
            ?: error("The bundled Letta Code runtime is missing from this desktop distribution")
        val configuration = installation.launchConfiguration(
            backendDirectory().apply { mkdirs() }.absolutePath,
        )
        val process = processLauncher.launch(configuration.command, configuration.environment)
        return RuntimeStartup(process, observeOutput(process))
    }

    private fun observeOutput(process: DesktopRuntimeProcess): LinkedBlockingQueue<RuntimeOutputEvent> {
        val events = LinkedBlockingQueue<RuntimeOutputEvent>()
        drain("stderr", process.stderr)
        drain(
            name = "stdout",
            reader = process.stdout,
            onLine = { events.put(RuntimeOutputEvent.Line(it)) },
            onComplete = { events.put(RuntimeOutputEvent.End) },
        )
        return events
    }

    private fun awaitListenUrl(startup: RuntimeStartup): String {
        pollForListenUrl(startup.events)?.let { return it }
        val exitCode = startup.process.exitCodeOrNull
        if (exitCode != null) error("Bundled Letta Code runtime exited before ready (exit=$exitCode)")
        error("Bundled Letta Code runtime did not announce a listen URL")
    }

    private fun pollForListenUrl(events: LinkedBlockingQueue<RuntimeOutputEvent>): String? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readyTimeoutMs)
        while (System.nanoTime() < deadline) {
            val remaining = deadline - System.nanoTime()
            when (val event = events.poll(remaining, TimeUnit.NANOSECONDS) ?: return null) {
                RuntimeOutputEvent.End -> return null
                is RuntimeOutputEvent.Line -> parseDesktopRuntimeListenUrl(event.value)?.let { return it }
            }
        }
        return null
    }

    private fun stop(process: DesktopRuntimeProcess) {
        val descendants = process.descendants
        descendants.destroyAlive()
        if (process.isAlive) process.destroy()
        if (process.isAlive && !process.waitFor(stopTimeoutMs)) {
            descendants.destroyAlive(forcibly = true)
            process.destroyForcibly()
            process.waitFor(stopTimeoutMs)
        } else {
            descendants.destroyAlive(forcibly = true)
        }
    }

    private fun List<DesktopRuntimeProcessHandle>.destroyAlive(forcibly: Boolean = false) {
        filter { it.isAlive }.forEach { process ->
            if (forcibly) process.destroyForcibly() else process.destroy()
        }
    }

    private fun drain(
        name: String,
        reader: BufferedReader,
        onLine: (String) -> Unit = {},
        onComplete: () -> Unit = {},
    ) {
        Thread {
            reader.useLines { lines ->
                lines.forEach { line ->
                    logLine("[$name] $line")
                    onLine(line)
                }
            }
            onComplete()
        }.apply { isDaemon = true; this.name = "letta-local-runtime-$name"; start() }
    }

    private data class RuntimeStartup(
        val process: DesktopRuntimeProcess,
        val events: LinkedBlockingQueue<RuntimeOutputEvent>,
    )

    private data class RuntimeLaunchConfiguration(
        val command: List<String>,
        val environment: Map<String, String>,
    )

    private fun DesktopLettaCodeInstallation.launchConfiguration(backendPath: String) =
        RuntimeLaunchConfiguration(
            command = listOf(
                nodeExecutable.absolutePath,
                lettaEntryPoint.absolutePath,
                "server",
                "--backend",
                "local",
                "--listen",
                "ws://127.0.0.1:0",
            ),
            environment = mapOf(
                "LETTA_LOCAL_BACKEND_EXPERIMENTAL" to "1",
                "LETTA_LOCAL_BACKEND_DIR" to backendPath,
            ),
        )

    private sealed interface RuntimeOutputEvent {
        data class Line(val value: String) : RuntimeOutputEvent
        data object End : RuntimeOutputEvent
    }
}

internal fun parseDesktopRuntimeListenUrl(line: String): String? =
    Regex("""Listening on (ws://(?:127\.0\.0\.1|localhost):\d+)\b""")
        .find(line)
        ?.groupValues
        ?.get(1)
