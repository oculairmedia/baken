package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.data.node.core.device.GenerationHost
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json

internal class DeviceJoinProcessTest {
    @BeforeTest
    fun requireLibrary(): Unit {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
    }

    @Test
    fun joinResumeRetireRestartAndReplace(): Unit = withHomes { root ->
        val ownerHome = root.resolve("host")
        val desktopHome = root.resolve("desktop")
        var previousPins = ""
        var owner = emptyList<String>()
        var finalHead = ""
        HostChild(ownerHome).use { host ->
            owner = host.publicOwner
            Child(desktopHome, "desktop", owner).use { desktop ->
                previousPins = desktop.next().removePrefix("desktop ")
                val generation = host.offer(previousPins)
                finalHead = exchange(host, desktop, previousPins, generation, 1)
                assertEquals(finalHead, exchange(host, desktop, previousPins, null, 1))
                host.peer.send("leave $generation")
                assertEquals("RETIRED", host.peer.next())
            }
        }
        HostChild(ownerHome).use { host ->
            assertEquals(owner, host.publicOwner)
            Child(desktopHome, "desktop", owner).use { old ->
                assertEquals("desktop $previousPins", old.next())
                start(host, old, previousPins, null)
                assertEquals("result RETIRED", host.peer.next())
                assertEquals("result PENDING", old.next())
            }
            Child(root.resolve("replacement"), "desktop", owner).use { fresh ->
                val pins = fresh.next().removePrefix("desktop ")
                assertNotEquals(previousPins, pins)
                assertNotEquals(finalHead, exchange(host, fresh, pins, host.offer(pins), 3))
            }
        }
    }

    @Test
    fun hardKillAtHostBoundaries(): Unit {
        val vectors = mapOf(
            "invite" to "cancelAndReconfirm", "redeem" to "resumePins", "pin" to "resumePins",
            "add" to "reuseAdd", "hostCommit" to "reuseAdd", "ack" to "reuseAdd",
        )
        for ((boundary, action) in vectors) withHomes { root ->
            val ownerHome = root.resolve("host")
            val host = HostChild(ownerHome)
            host.use {
                Child(root.resolve("desktop"), "desktop", host.publicOwner).use { desktop ->
                    val pins = desktop.next().removePrefix("desktop ")
                    val natural = boundary == "invite"
                    start(host, desktop, pins, host.offer(pins), boundary, abortable = !natural)
                    assertEquals("cut $boundary", host.peer.next())
                    host.peer.close()
                    val killed = System.nanoTime()
                    if (!natural) desktop.send("abort")
                    assertEquals("result PENDING", desktop.next())
                    println("DJ timing $boundary kill-to-result=${elapsedMs(killed)}ms natural=$natural")
                    HostChild(ownerHome).use { reopened ->
                        assertEquals(action, reopened.recovery, boundary)
                        val newOffer = if (boundary == "invite") reopened.offer(pins) else null
                        exchange(reopened, desktop, pins, newOffer, 1)
                    }
                }
            }
        }
    }

    @Test
    fun hardKillAtDesktopBoundaries(): Unit = withHomes { root ->
        HostChild(root.resolve("host")).use { host ->
            val home = root.resolve("desktop")
            val pins = Child(home, "desktop", host.publicOwner + "keys").use { desktop ->
                desktop.next().removePrefix("desktop ").also { assertEquals("cut keys", desktop.next()) }
            }
            Child(home, "desktop", host.publicOwner).use { desktop ->
                assertEquals("desktop $pins", desktop.next(), "resumeKeys")
                val generation = host.offer(pins)
                host.peer.send("listen ${pins.substringBefore(' ')} $generation abortable")
                desktop.send("dial $DEVICE_JOIN ${host.ticket} desktopCommit")
                assertEquals("cut desktopCommit", desktop.next())
            }
            host.peer.send("abort")
            assertEquals("result PENDING", host.peer.next())
            Child(home, "desktop", host.publicOwner).use { desktop ->
                assertEquals("desktop $pins", desktop.next())
                host.peer.send("recover")
                assertEquals("recovery reuseAdd", host.peer.next())
                exchange(host, desktop, pins, null, 1)
            }
        }
    }

    @Test
    fun hardKillAtLeaveBoundaries(): Unit {
        val boundaries = mapOf(
            "drainIntent" to "continueDrain", "retire" to "finishRevoke", "revoke" to "reuseRevoke", "publish" to "reuseRevoke",
        )
        for ((boundary, recovery) in boundaries) withHomes { root ->
            val home = root.resolve("host")
            HostChild(home).use { host ->
                Child(root.resolve("desktop"), "desktop", host.publicOwner).use { desktop ->
                    val pins = desktop.next().removePrefix("desktop ")
                    val generation = host.offer(pins)
                    exchange(host, desktop, pins, generation, 1)
                    host.peer.send("leave $generation $boundary")
                    assertEquals("cut $boundary", host.peer.next())
                    host.close()
                    HostChild(home).use { reopened ->
                        assertEquals(recovery, reopened.recovery, boundary)
                        start(reopened, desktop, pins, null)
                        assertEquals(if (boundary == "drainIntent") "result ROUTE_DENIED" else "result RETIRED", reopened.peer.next())
                        assertEquals("result PENDING", desktop.next())
                        reopened.peer.send("leave $generation")
                        assertEquals("RETIRED", reopened.peer.next())
                        reopened.peer.send("operations")
                        assertEquals("operations 2", reopened.peer.next())
                    }
                }
            }
        }
    }

    private fun exchange(host: HostChild, desktop: Child, pins: String, generation: String?, operations: Int): String {
        start(host, desktop, pins, generation)
        val head = desktop.next().removePrefix("active ")
        assertEquals("active $head $operations", host.peer.next())
        desktop.send("disconnect")
        assertEquals("result $DEVICE_DISCONNECTED", desktop.next())
        assertEquals("result $DEVICE_DISCONNECTED", host.peer.next())
        return head
    }

    private fun start(
        host: HostChild,
        desktop: Child,
        pins: String,
        generation: String?,
        boundary: String? = null,
        abortable: Boolean = false,
    ) {
        val suffix = boundary?.let { " $it" }.orEmpty()
        host.peer.send("listen ${pins.substringBefore(' ')} ${generation ?: "-"}$suffix")
        val protocol = if (generation == null) DEVICE_RESUME else DEVICE_JOIN
        val abort = if (abortable) " abortable" else ""
        desktop.send("dial $protocol ${host.ticket}$abort")
    }

    private fun withHomes(run: (File) -> Unit) {
        val root = Files.createTempDirectory("device-join-process").toFile()
        try { run(root) } finally { root.deleteRecursively() }
    }
}

private class HostChild(home: File) : AutoCloseable {
    val peer = Child(home, "host")
    private val hello = try { peer.next().split(' ') } catch (error: Throwable) { peer.close(); throw error }
    val publicOwner = hello.drop(1).take(3)
    val ticket = hello.last()
    val recovery = try { peer.next().removePrefix("recovery ") } catch (error: Throwable) { peer.close(); throw error }
    fun offer(pins: String): String {
        peer.send("offer $pins")
        return peer.next().removePrefix("offer ")
    }
    override fun close() = peer.close()
}

private class Child(home: File, side: String, publicOwner: List<String> = emptyList()) : AutoCloseable {
    private val started = System.nanoTime()
    private val process = launch(home, side, publicOwner)
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
    private val output = LinkedBlockingQueue<String>()
    private val input = process.outputStream.bufferedWriter()

    init {
        thread(isDaemon = true, name = "device-join-$side-output") {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.filter { it.startsWith("DJ ") }.forEachIndexed { index, line ->
                        if (index == 0) println("DJ timing $side JVM-to-ready=${elapsedMs(started)}ms")
                        output.add(line.removePrefix("DJ "))
                    }
                }
            } finally { output.add("EOF") }
        }
    }

    fun send(message: String) { input.write("$message\n"); input.flush() }
    fun next(): String {
        val wait = minOf(TimeUnit.SECONDS.toNanos(35), deadline - System.nanoTime())
        val line = checkNotNull(output.poll(wait, TimeUnit.NANOSECONDS)) { "Device join child timed out" }
        check(line != "EOF") { "Device join child exited before reporting" }
        return line
    }

    override fun close() {
        process.destroyForcibly()
        check(process.waitFor(10, TimeUnit.SECONDS)) { "Device join child did not exit" }
        runCatching { input.close() }
    }
}

private fun launch(home: File, side: String, owner: List<String>): Process {
    check(home.mkdirs() || home.isDirectory)
    val java = File(System.getProperty("java.home"), if (File.separatorChar == '\\') "bin/java.exe" else "bin/java")
    val properties = listOf("java.library.path", "jna.library.path").mapNotNull { key ->
        System.getProperty(key)?.let { "-D$key=$it" }
    }
    val entry = listOf("-cp", childClasspath(), DeviceJoinProcessPeer::class.java.name, side, home.absolutePath)
    val args = properties + "-Duser.home=${home.absolutePath}" + entry + owner
    val argfile = home.resolve("child.args")
    argfile.writeText(args.joinToString("\n") { arg -> "\"${arg.replace("\\", "\\\\").replace("\"", "\\\"")}\"" })
    return ProcessBuilder(java.absolutePath, "@${argfile.absolutePath}")
        .directory(home).redirectError(ProcessBuilder.Redirect.INHERIT).start()
}

private fun childClasspath(): String {
    val anchors = listOf(
        DeviceJoinProcessPeer::class.java, GenerationHost::class.java, Job::class.java, Json::class.java, Unit::class.java,
    )
    val sources = anchors.mapNotNull { it.protectionDomain.codeSource?.location?.toURI()?.let(::File) }
    val urls = generateSequence(DeviceJoinProcessPeer::class.java.classLoader) { it.parent }
        .filterIsInstance<URLClassLoader>().flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()) }
    val property = System.getProperty("java.class.path").split(File.pathSeparator).filter(String::isNotEmpty).map(::File)
    return (sources.asSequence() + urls + property.asSequence()).map(File::getAbsolutePath).distinct().joinToString(File.pathSeparator)
}

private fun elapsedMs(start: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
