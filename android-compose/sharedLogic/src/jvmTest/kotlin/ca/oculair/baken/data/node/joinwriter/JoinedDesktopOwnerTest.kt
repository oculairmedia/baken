package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.claimCoreLibrary
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JoinedDesktopOwnerTest {
    @Test
    fun startsAndClosesWhileRunBlockingThreadIsBlocked(): Unit = kotlinx.coroutines.runBlocking {
        val active = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val handle = launchJoinedOwner(this, {}) { register ->
            val connection = launch { active.countDown(); kotlinx.coroutines.awaitCancellation() }
            register { connection.cancelAndJoin(); stopped.countDown() }
        }
        try {
            val started = System.nanoTime()
            assertTrue(active.await(5, java.util.concurrent.TimeUnit.SECONDS))
            handle.close()
            assertEquals(0L, stopped.count)
            assertTrue(System.nanoTime() - started < 5_000_000_000L)
        } finally {
            handle.close()
        }
    }

    @Test
    fun backgroundFailureDoesNotEscape(): Unit = kotlinx.coroutines.runBlocking {
        val reported = java.util.concurrent.CountDownLatch(1)
        val handle = launchJoinedOwner(this, { reported.countDown() }) { error("private detail") }
        try {
            assertTrue(reported.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            handle.close()
        }
    }

    @Test
    fun disabledDoesNotTouchRuntimeOrFolders(): Unit = runTest {
        val messages = mutableListOf<String>()
        val directory = Files.createTempDirectory("joined-disabled").toFile()
        try {
            val unavailable = directory.resolve("missing")
            assertNull(startJoinedDesktopOwner(this, null, unavailable, unavailable, unavailable) { messages += it })
            assertFalse(unavailable.exists())
            assertEquals(emptyList(), messages)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun sameLibraryBothOrdersAndMismatchDoesNotReplaceIt(): Unit {
        withLibraryOverride { property ->
            val ordinary = File("ordinary-core").canonicalFile
            val joined = ordinary.resolveSibling("./${ordinary.name}")
            for ((first, second) in listOf(ordinary to joined, joined to ordinary)) {
                System.clearProperty(property)
                claimCoreLibrary(first)
                claimCoreLibrary(second)
                assertFailsWith<IllegalStateException> { claimCoreLibrary(File("different-core")) }
                assertEquals(ordinary.path, System.getProperty(property))
            }
        }
    }

    @Test
    fun startupRefusalDoesNotLogPrivatePath(): Unit = runTest {
        withLibraryOverride { property ->
            val messages = mutableListOf<String>()
            val first = File("ordinary-core").canonicalFile
            System.setProperty(property, first.path)
            val secret = File("private-key-must-not-appear")
            assertNull(startJoinedDesktopOwner(this, secret, File("node.exe"), secret, secret) { messages += it })
            assertEquals(listOf("refused: core library override differs"), messages)
            assertEquals(first.path, System.getProperty(property))
        }
    }
}

private inline fun withLibraryOverride(test: (String) -> Unit) {
    val property = "uniffi.component.baken_core.libraryOverride"
    val prior = System.getProperty(property)
    try {
        test(property)
    } finally {
        if (prior == null) System.clearProperty(property) else System.setProperty(property, prior)
    }
}
