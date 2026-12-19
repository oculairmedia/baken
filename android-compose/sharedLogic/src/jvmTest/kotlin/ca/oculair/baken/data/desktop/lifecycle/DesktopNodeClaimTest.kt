package ca.oculair.baken.data.desktop.lifecycle

import dev.nucleusframework.core.runtime.SingleInstanceManager
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

class DesktopNodeClaimTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun repeatedCanonicalClaimExcludesAnotherProcessUntilExitWithoutChangingContents() {
        val backend = root.resolve("backend")
        val lock = DesktopNodeClaim.directory(backend.toFile()).resolve("writer.lock")
        Files.writeString(lock, "retain")
        probe(backend, "held") {
            FileChannel.open(lock, WRITE).use { assertNull(it.tryLock()) }
            probe(backend.resolve("."), "busy")
            probe(root.resolve("independent"), "held")
        }
        probe(backend, "held")
        assertEquals("retain", Files.readString(lock))
    }

    @Test
    fun secondLaunchRestoresPrimaryWithoutTakingTheWriterLock() {
        val backend = root.resolve("restore")
        probe(backend, "primary", "launch") { primary ->
            probe(backend, "forwarded", "launch")
            primary.expect("restored")
            probe(backend, "busy")
        }
        probe(backend, "primary", "launch")
    }

    @Test
    fun aBackendAdoptedAfterLaunchRestoresThePrimaryOnItsNextLaunch() {
        val launched = root.resolve("launched")
        val adopted = root.resolve("adopted")
        probe(launched, "primary", "adopt", adopted) { primary ->
            probe(adopted, "forwarded", "launch")
            primary.expect("restored")
            probe(adopted, "busy")
        }
        probe(adopted, "primary", "launch")
    }

    @Test
    fun aClaimSelectsTheExitBeforeRelaunchUpdate() {
        probe(root.resolve("update"), "cold", "update")
    }

    @Test
    fun refusesUnavailableStorageAndNonFileLocks() {
        val backend = Files.createFile(root.resolve("file"))
        assertFailsWith<IOException> { DesktopNodeClaim.directory(backend.toFile()) }
        assertFalse(DesktopNodeClaim.acquire(backend.toFile()))
        val blocked = root.resolve("blocked").toFile()
        Files.createDirectory(DesktopNodeClaim.directory(blocked).resolve("writer.lock"))
        assertFalse(DesktopNodeClaim.acquire(blocked))
    }

    @Test
    fun refusesLinkedClaimDirectoryAndLinkedLock() {
        val backend = Files.createDirectory(root.resolve("backend"))
        val other = Files.createDirectory(root.resolve("other"))
        try {
            Files.createSymbolicLink(backend.resolve(".baken-desktop"), other)
        } catch (denied: FileSystemException) {
            assumeFalse(File.separatorChar == '\\', "Windows symbolic link privilege unavailable")
            throw denied
        }
        assertFailsWith<IOException> { DesktopNodeClaim.directory(backend.toFile()) }
        assertFalse(DesktopNodeClaim.acquire(backend.toFile()))
        assertFalse(Files.exists(other.resolve("writer.lock")))

        val target = Files.writeString(other.resolve("target"), "untouched")
        val linked = root.resolve("linked").toFile()
        Files.createSymbolicLink(DesktopNodeClaim.directory(linked).resolve("writer.lock"), target)
        assertFalse(DesktopNodeClaim.acquire(linked))
        assertEquals("untouched", Files.readString(target))
    }

    @Test
    fun refusesHardLinkedUnixLocksBeforeOpeningAnotherDescriptor() {
        assumeTrue("unix" in root.fileSystem.supportedFileAttributeViews())
        val backend = root.resolve("linked").toFile()
        val existing = Files.writeString(root.resolve("existing"), "retain")
        Files.createLink(DesktopNodeClaim.directory(backend).resolve("writer.lock"), existing)
        FileChannel.open(existing, WRITE).use { channel ->
            channel.lock().use {
                assertFalse(DesktopNodeClaim.acquire(backend))
                probe(root.resolve("linked"), "busy")
            }
        }
        probe(root.resolve("linked"), "busy")
        assertEquals("retain", Files.readString(existing))
    }

    @Test
    fun newlyCreatedPosixFilesArePrivateAndSharedDirectoryIsRejected() {
        assumeTrue("posix" in root.fileSystem.supportedFileAttributeViews())
        val backend = root.resolve("private")
        probe(backend, "held")
        val directory = backend.resolve(".baken-desktop")
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory))
        val lock = directory.resolve("writer.lock")
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(lock))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertFalse(DesktopNodeClaim.acquire(backend.toFile()))
    }

    // Always use children for successful claims, so the test worker never keeps a temp file locked.
    private fun probe(
        backend: Path,
        expected: String,
        mode: String = "lock",
        adopted: Path? = null,
        inspect: (BufferedReader) -> Unit = {},
    ) {
        val child = process(backend, mode, adopted).start()
        val output = child.inputStream.bufferedReader()
        try {
            output.expect(expected)
            inspect(output)
            child.outputStream.close()
            assertTrue(child.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, child.exitValue())
        } finally {
            // Unblock a timed-out read before closing the reader from this thread.
            if (child.isAlive) child.destroyForcibly().waitFor(15, TimeUnit.SECONDS)
            output.close()
        }
    }

    private fun BufferedReader.expect(expected: String) {
        val message = CompletableFuture.supplyAsync {
            lineSequence().firstOrNull { it.startsWith("claim:") }
        }.get(15, TimeUnit.SECONDS)
        assertEquals("claim:$expected", message)
    }

    private fun process(backend: Path, mode: String, adopted: Path?): ProcessBuilder {
        val launcher = if (File.separatorChar == '\\') "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", launcher)
        val classpath = listOf(
            DesktopNodeClaimProbe::class.java, DesktopNodeClaim::class.java, Unit::class.java,
            Job::class.java, SingleInstanceManager::class.java,
        ).map { Path.of(it.protectionDomain.codeSource.location.toURI()) }.distinct().joinToString(File.pathSeparator)
        return ProcessBuilder(
            listOfNotNull(
                java.toString(), "-Xmx64m", "-Duser.home=$root", "-Djava.io.tmpdir=$root", "-cp", classpath,
                DesktopNodeClaimProbe::class.java.name, mode, backend.toString(), adopted?.toString(),
            ),
        ).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
            environment()["HOME"] = root.toString()
            environment()["USERPROFILE"] = root.toString()
        }
    }
}

/** No window, node or runtime. Closing the control pipe ends the process and releases its OS locks. */
internal object DesktopNodeClaimProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val backend = File(args[1])
        val mode = args.first()
        if (mode == "launch" || mode == "adopt") {
            restore(backend, adopted = args.getOrNull(2)?.let(::File))
        } else if (mode == "update") {
            check(DesktopNodeClaim.acquire(backend))
            signal(if (System.getProperty(DesktopNodeClaim.HOT_UPDATE_DISABLED) == "true") "cold" else "hot")
        } else if (DesktopNodeClaim.acquire(backend)) {
            check(DesktopNodeClaim.acquire(File(backend, ".")))
            signal("held")
            readlnOrNull()
        } else {
            signal("busy")
        }
    }

    private fun restore(backend: File, adopted: File?) {
        if (!DesktopNodeLaunch.claim(backend, emptyArray())) {
            signal("forwarded")
            return
        }
        if (adopted != null) check(DesktopNodeLaunch.adopt(adopted))
        runBlocking {
            val collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                DesktopNodeLaunch.collectRestores { signal("restored") }
            }
            signal("primary")
            readlnOrNull()
            collector.cancelAndJoin()
        }
    }

    private fun signal(message: String) {
        println("claim:$message")
        System.out.flush()
    }
}
