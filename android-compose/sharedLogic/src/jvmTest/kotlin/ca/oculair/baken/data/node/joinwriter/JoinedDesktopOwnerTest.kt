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
import kotlinx.serialization.json.JsonObject

class JoinedDesktopOwnerTest {
    private val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job())

    @kotlin.test.AfterTest
    fun closeScope() { testScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }

    @Test
    fun startsAndClosesWhileRunBlockingThreadIsBlocked(): Unit = kotlinx.coroutines.runBlocking {
        val active = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val handle = launchJoinedOwner(testScope, {}) { register ->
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
        val handle = launchJoinedOwner(testScope, { reported.countDown() }) { error("private detail") }
        try {
            assertTrue(reported.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            handle.close()
        }
    }

    @Test
    fun profileGenerationReuseAndGatewayRotation(): Unit {
        val dir = Files.createTempDirectory("joined-inputs")
        try {
            JoinedRoot.open(dir, create = true).use { root ->
                val catalog = JsonObject(mapOf("main" to JsonObject(emptyMap())))
                val profiles = JoinedProfiles(catalog, mapOf("main" to "openai/first"))
                root.updateProfiles(profiles)
                val first = root.profileEnvironment()
                root.updateProfiles(profiles)
                assertEquals(first, root.profileEnvironment())
                root.updateProfiles(JoinedProfiles(catalog, mapOf("main" to "openai/second")))
                assertTrue(first != root.profileEnvironment())
                root.installGateway("http://127.0.0.1:1234/v1", "first")
                root.installGateway("http://127.0.0.1:4321/v1", "second")
                assertEquals("second", root.environment()["OPENAI_API_KEY"])
                assertEquals("http://127.0.0.1:4321/v1", root.environment()["OPENAI_BASE_URL"])
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun disabledDoesNotTouchRuntimeOrFolders(): Unit = runTest {
        val messages = mutableListOf<String>()
        val directory = Files.createTempDirectory("joined-disabled").toFile()
        try {
            val unavailable = directory.resolve("missing")
            val handle = startJoinedDesktopOwner(testScope, null, { error("runtime lookup") }, { error("library lookup") }) {
                messages += it
            }
            assertNull(handle)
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
            val reported = java.util.concurrent.CountDownLatch(1)
            val handle = startJoinedDesktopOwner(testScope, secret, { File("node.exe") to secret }, { secret }) {
                messages += it
                reported.countDown()
            }
            try {
                assertTrue(reported.await(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                handle?.close()
            }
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
