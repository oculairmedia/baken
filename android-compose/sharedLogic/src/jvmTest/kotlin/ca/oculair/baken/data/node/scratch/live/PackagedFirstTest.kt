package ca.oculair.baken.data.node.scratch.live

import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir

@EnabledIfSystemProperty(named = "scratch.node", matches = ".+")
@Timeout(100)
class PackagedFirstTest {
    @TempDir lateinit var parent: Path

    @Test fun authenticatedFirstEnrollmentFromEmptyRoots() {
        side("install").use { installer ->
            installer.approve()
            check(installer.line().matches(Regex("managed-enrolled [0-9a-f]{64} [0-9a-f]{64}")))
            installer.success()
        }
        check(parent.resolve("managed-pair/membership").toFile().isFile)
        check(!parent.resolve("managed-pair/host/managed").toFile().exists())
        verifyFreshSessionRetirement(parent)
        side("desktop").use { duplicate -> duplicate.approve(); duplicate.denied() }
    }

    @Test fun decliningEitherGrantCreatesNoEnrollment() {
        for (role in listOf("install", "host", "desktop")) {
            side(role).use { side -> side.membership(); side.send("deny"); side.denied() }
            side(role).use { side ->
                side.membership()
                side.send("approve-desktop-membership")
                side.transport()
                side.send("deny")
                side.denied()
            }
        }
        check(!parent.resolve("managed-pair").toFile().exists() && !parent.resolve("managed-desktop").toFile().exists())
    }

    private fun side(role: String): FirstSide {
        val project = File(checkNotNull(System.getProperty("scratch.root")))
        val wrapper = project.resolve("android-compose/iroh-wrapper-cli/build/install/meridian-iroh-wrapper/bin/meridian-iroh-wrapper")
        return FirstSide(ProcessBuilder(wrapper.path, "managed-pair-$role-v1").directory(parent.toFile()).apply {
            environment().clear()
            environment()["HOME"] = parent.toString()
            environment()["JAVA_HOME"] = System.getProperty("java.home")
            environment()["PATH"] = "/usr/bin:/bin"
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start(), parent)
    }
}

private class FirstSide(val process: Process, private val parent: Path) : AutoCloseable {
    private val input = process.inputReader()
    private val output = process.outputWriter()
    fun line() = checkNotNull(input.readLine()) { "Packaged enrollment ended early" }
    fun send(value: String) { output.write(value); output.newLine(); output.flush() }
    fun membership() { send(parent.toRealPath().toString()); check(line().contains("node.takeover")) }
    fun transport() { check(line().contains("unrestricted admin.full")) }
    fun approve() { membership(); send("approve-desktop-membership"); transport(); send("approve-unrestricted-transport") }
    fun success() = check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0)
    fun denied() = check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() != 0)
    override fun close() { if (process.isAlive) process.destroyForcibly().waitFor() }
}
