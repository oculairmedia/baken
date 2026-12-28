package ca.oculair.baken.data.controller.node.iroh

import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

class AtomicReplacementTest {
    @Test
    fun retriesTwoSharingFailures(): Unit {
        val pauses = mutableListOf<Long>()
        var attempts = 0
        retryAtomicReplacement(windows = true, pause = { pauses.add(it) }) {
            when (++attempts) {
                1 -> throw AccessDeniedException("held")
                2 -> throw FileSystemException(
                    "held", null, "The process cannot access the file because it is being used by another process",
                )
                else -> Unit
            }
        }
        assertEquals(3, attempts)
        assertTrue(pauses[1] > pauses[0])
    }

    @Test
    fun exhaustionPreservesOriginalFailureAndTarget(): Unit {
        val path = Files.createTempFile("atomic-retry", ".txt")
        try {
            Files.writeString(path, "old")
            val original = AccessDeniedException(path.toString())
            var attempts = 0
            var waited = 0L
            val failure = assertFailsWith<AccessDeniedException> {
                retryAtomicReplacement(windows = true, pause = { waited += it }) {
                    throw if (++attempts == 1) original else AccessDeniedException(path.toString())
                }
            }
            assertSame(original, failure)
            assertEquals(attempts - 1, failure.suppressed.size)
            assertTrue(waited in 1L..2_000L)
            assertEquals("old", Files.readString(path))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun neverRetriesOtherIoFailuresOrOnLinux(): Unit {
        for ((windows, failure) in listOf(true to IOException("other"), false to AccessDeniedException("held"))) {
            assertSame(failure, assertFailsWith<IOException> {
                retryAtomicReplacement(windows, pause = { error("unexpected retry") }) { throw failure }
            })
        }
    }

    @Test
    fun replacesAfterWindowsHandleDisallowsDelete(): Unit {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val dir = Files.createTempDirectory("atomic-sharing")
        val target = Files.writeString(dir.resolve("target"), "old")
        val source = Files.writeString(dir.resolve("source"), "new")
        val opened = CountDownLatch(1)
        val denied = CountDownLatch(1)
        val holder = thread {
            FileChannel.open(target, READ, NOSHARE_DELETE).use {
                opened.countDown()
                check(denied.await(5, TimeUnit.SECONDS))
                Thread.sleep(200)
            }
        }
        try {
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            assertFailsWith<FileSystemException> { replaceAtomically(source, target, windows = false) }
            denied.countDown()
            replaceAtomically(source, target)
            assertEquals("new", Files.readString(target))
        } finally {
            denied.countDown()
            holder.join()
            dir.toFile().deleteRecursively()
        }
    }
}
