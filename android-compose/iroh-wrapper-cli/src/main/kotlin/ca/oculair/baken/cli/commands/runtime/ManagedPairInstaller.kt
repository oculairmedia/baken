package ca.oculair.baken.cli.commands.runtime

import java.io.File
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** No shell and no ambient provider or JVM options in either role. */
internal fun installManagedPair(parent: Path): String {
    val jar = File(ManagedFirstCommand::class.java.protectionDomain.codeSource.location.toURI())
    val wrapper = jar.parentFile.parentFile.resolve("bin/meridian-iroh-wrapper").canonicalFile
    fun launch(role: String) = InstallerRole(ProcessBuilder(wrapper.path, "managed-pair-$role-v1").apply {
        directory(parent.toFile())
        environment().clear()
        environment().putAll(mapOf("PATH" to "/usr/bin:/bin", "JAVA_HOME" to System.getProperty("java.home"), "HOME" to parent.toString()))
        redirectError(ProcessBuilder.Redirect.DISCARD)
    }.start(), parent)
    return launch("desktop").use { desktop ->
        desktop.approve()
        val shell = desktop.line().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
        launch("host").use { host ->
            host.approve()
            host.send(shell)
            desktop.send(host.line())
            val result = host.line().also { require(it.matches(Regex("managed-enrolled [0-9a-f]{64} [0-9a-f]{64}"))) }
            host.success()
            desktop.success()
            result
        }
    }
}

private class InstallerRole(private val process: Process, private val parent: Path) : AutoCloseable {
    private val input = process.inputStream.buffered()
    private val output = process.outputWriter()
    private val reader = Executors.newSingleThreadExecutor { task -> Thread(task, "managed-role-read").apply { isDaemon = true } }
    fun line(): String = reader.submit<String> { readTrialLine(input) }.get(45, TimeUnit.SECONDS)
    fun send(value: String) { output.write(value); output.newLine(); output.flush() }
    fun approve() {
        send(parent.toString())
        check(line() == "Desktop membership: ui catalog catalog.write approve store node.replicate node.execute node.takeover")
        send("approve-desktop-membership")
        check(line() == "Separate transport grant: unrestricted admin.full")
        send("approve-unrestricted-transport")
    }
    fun success() { check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) }
    override fun close() {
        try {
            process.outputStream.close()
        } finally {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            reader.shutdownNow()
            input.close()
        }
    }
}
