package ca.oculair.baken.data.node.joinwriter

import com.sun.jna.Native
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WriterCrashTest {
    @Test
    fun refuseUnsupportedPlatform() {
        if (isWindows()) return
        assertFailsWith<IllegalStateException> { WindowsWriterJob.start(javaExe(), emptyList(), Path.of("."), emptyMap()) }
    }

    @Test
    fun hardKillSupervisor() {
        if (!isWindows()) return
        verifyCrash("running", listOf("child", "leaf"))
        verifyCrash("suspended", listOf("child"))
    }

    private fun verifyCrash(mode: String, roles: List<String>) {
        val dir = Files.createTempDirectory("job crash ")
        val owner = ProcessBuilder(command(mode)).directory(dir.toFile()).inheritIO().start()
        var children = emptyList<ProcessHandle>()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!Files.exists(dir.resolve("ready"))) {
                check(owner.isAlive && System.nanoTime() < deadline)
                Thread.sleep(25)
            }
            children = owner.descendants().use { it.toList() }
            val expected = roles.map { Files.readString(dir.resolve(it)).toLong() }
            val names = children.joinToString { "${it.pid()}:${it.info().command().orElse("unknown")}" }
            check(expected.distinct().size == roles.size && expected.all { pid -> children.any { it.pid() == pid && it.isAlive } }) {
                "$mode expected live $expected among $names"
            }
            owner.destroyForcibly()
            check(owner.waitFor(5, TimeUnit.SECONDS)) { "Supervisor survived: $names" }
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (children.any { it.isAlive } && System.nanoTime() < limit) Thread.sleep(25)
            assertTrue(children.none { it.isAlive }, "$mode survivors ${children.filter { it.isAlive }} among $names")
        } finally {
            owner.destroyForcibly()
            children.forEach { if (it.isAlive) it.destroyForcibly() }
            dir.toFile().deleteRecursively()
        }
    }
}

private fun isWindows() = System.getProperty("os.name").startsWith("Windows")
private fun javaExe() = Path.of(System.getProperty("java.home"), "bin", "java.exe")
private fun command(mode: String): List<String> {
    val classes = listOf(CrashOwner::class.java, WindowsWriterJob::class.java, Native::class.java, Unit::class.java)
    val path = classes.joinToString(File.pathSeparator) { File(it.protectionDomain.codeSource.location.toURI()).path }
    return listOf(javaExe().toString(), "-cp", path, CrashOwner::class.java.name, mode)
}

internal object CrashOwner {
    @JvmStatic
    fun main(args: Array<String>) {
        when (val mode = args.single()) {
            "child" -> {
                Files.writeString(Path.of(mode), ProcessHandle.current().pid().toString())
                ProcessBuilder(command("leaf")).start().waitFor()
            }
            "leaf" -> {
                Files.writeString(Path.of(mode), ProcessHandle.current().pid().toString())
                Files.createFile(Path.of("ready"))
            }
            else -> {
                val env = mapOf("SystemRoot" to System.getenv("SystemRoot"))
                WindowsWriterJob.start(javaExe(), command("child").drop(1), Path.of("").toAbsolutePath(), env) { pid ->
                    if (mode == "suspended") {
                        Files.writeString(Path.of("child"), pid.toString())
                        Files.createFile(Path.of("ready"))
                        CountDownLatch(1).await()
                    }
                }
            }
        }
        CountDownLatch(1).await()
    }
}
