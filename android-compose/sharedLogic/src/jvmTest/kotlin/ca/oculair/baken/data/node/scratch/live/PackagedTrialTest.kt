package ca.oculair.baken.data.node.scratch.live

import kotlin.test.assertTrue
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

/** Exercises the installed command, real enrollment carrier, native store and pinned App Server. */
@EnabledIfSystemProperty(named = "scratch.node", matches = ".+")
@Timeout(240)
class PackagedTrialTest {
    @Test
    fun provisionDuplicateDenialAndColdReopen() = runBlocking {
        ScratchPair().use { pair ->
            pair.invitation.pair {
                val root = pair.host.dir.parentFile
                val project = File(checkNotNull(System.getProperty("scratch.root")))
                val child = root.resolve("trial-child")
                val node = checkNotNull(System.getProperty("scratch.node"))
                val entry = project.resolve("android-compose/build/pinned/runtime/node_modules/@letta-ai/letta-code/letta.js")
                val loader = project.resolve("scripts/appserver/runtime-patches/letta-code-patch-register.mjs")
                child.writeText("#!/bin/sh\nexport NODE_OPTIONS='--import=${loader.toURI()}'\nexec '$node' '${entry.path}' \"\$@\"\n")
                check(child.setExecutable(true, true))
                fun launch(reopen: Boolean) = Attempt(project, root, pair, child, reopen)
                launch(false).use { first ->
                    first.enroll(pair)
                    first.ready()
                    launch(true).use { duplicate ->
                        duplicate.enroll(pair)
                        duplicate.denied()
                    }
                    first.disconnect()
                    first.stop()
                }
                assertTrue(pair.host.managed.resolve("ready-v3").isFile)
                launch(true).use { second ->
                    second.enroll(pair)
                    second.ready()
                    second.stop()
                }
                assertTrue(pair.host.managed.resolve("ready-v3").isFile)
                check(!pair.host.managed.resolve("open-v3").exists())
                Attempt(project, root, pair, File("/usr/bin/false").canonicalFile, true).use { failed ->
                    failed.enroll(pair)
                    failed.denied()
                }
                assertTrue(pair.host.managed.resolve("open-v3").isFile)
                check(!pair.host.managed.resolve("ready-v3").exists())
            }
        }
    }
}

private class Attempt(project: File, root: File, pair: ScratchPair, child: File, reopen: Boolean) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor()
    private val command = project.resolve("android-compose/iroh-wrapper-cli/build/install/meridian-iroh-wrapper/bin/meridian-iroh-wrapper")
    private val process = ProcessBuilder(command.path, "app-server-managed-trial-v1").directory(root).apply {
        environment().clear()
        environment().putAll(mapOf("PATH" to File(System.getProperty("scratch.node")).parent + ":/usr/bin:/bin",
            "JAVA_HOME" to System.getProperty("java.home"), "HOME" to root.path))
        redirectError(root.resolve("packaged-${System.nanoTime()}.log"))
    }.start()
    private val input = process.inputReader()
    private val output = process.outputWriter()
    private var carrier: AutoCloseable? = null
    init {
        val library = project.resolve("core/target/debug/libbaken_core.so").canonicalFile
        val request = listOf("runtime-host-v3-trial-v1", if (reopen) "reopen" else "provision", root.canonicalPath,
            pair.host.id, pair.desktop.id, library.path, digest(library), child.canonicalPath, digest(child))
        output.write(request.joinToString("\n", postfix = "\n"))
        output.flush()
    }
    suspend fun enroll(pair: ScratchPair) {
        val ticket = checkNotNull(line()) { "No packaged enrollment ticket" }
        output.write(pair.invitation.workerProof().replace(' ', '\n') + "\n")
        output.flush()
        carrier = pair.invitation.connectWorker(ticket, "baken/managed-trial/1".encodeToByteArray())
    }
    fun ready() { check(readiness() == "managed-trial-ready-v1") { "Packaged trial did not become ready" } }
    fun denied() { check(readiness() == null && process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() != 0) }
    private fun readiness(): String? = executor.submit<String?> {
        generateSequence(input::readLine).firstOrNull { it == "managed-trial-ready-v1" }
    }.get(75, TimeUnit.SECONDS)
    fun stop() {
        output.write("stop\n")
        output.flush()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "Packaged trial did not stop cleanly" }
    }
    private fun line(): String? = executor.submit<String?> { input.readLine() }.get(75, TimeUnit.SECONDS)
    fun disconnect() {
        carrier?.close()
        carrier = null
    }
    override fun close() {
        disconnect()
        process.outputStream.close()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroy()
            if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        }
        executor.shutdownNow()
    }
    private fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath())).toHexString()
}
