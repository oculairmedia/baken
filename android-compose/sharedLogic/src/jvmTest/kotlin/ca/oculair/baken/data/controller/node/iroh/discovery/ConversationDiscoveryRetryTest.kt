package ca.oculair.baken.data.controller.node.iroh.discovery

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationDiscoveryRetryTest {
    @Test
    fun changingFolderCannotStarveAnotherEligibleRetry() = runTest {
        val root = createTempDirectory("discovery-fair-retry").toFile()
        try {
            val changing = File(root, "a").apply { mkdir() }
            File(root, "b").mkdir()
            var now = 0L
            val attempts = mutableListOf<String>()
            val discovery = ConversationDiscovery(root, null, { it }, retryScope = { backgroundScope }) { now }
            val retrieve: suspend (String, Long) -> Boolean = { id, _ ->
                attempts += id
                false
            }
            discovery.prime(true, { _, _, _ -> }, retrieve)
            for (passTime in listOf(60_000L, 65_000L)) {
                now = passTime
                check(changing.setLastModified(changing.lastModified() + 10_000))
                discovery.prime(true, { _, _, _ -> }, retrieve)
                runCurrent()
            }
            assertEquals(listOf("a", "b", "a", "b"), attempts)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationCannotLoseAcceptedAnnouncement() = runTest {
        val root = createTempDirectory("discovery-accepted-notice").toFile()
        val release = CompletableDeferred<Unit>()
        try {
            val announcing = CompletableDeferred<Unit>()
            val announced = mutableListOf<String>()
            var now = 0L
            val discovery = ConversationDiscovery(root, null, { it }, onPrimed = { id, _ ->
                announcing.complete(Unit)
                release.await()
                announced += id
            }) { now }
            discovery.prime(true, { _, _, _ -> }) { _, _ -> true }
            File(root, "a").mkdir()
            check(root.setLastModified(root.lastModified() + 10_000))
            now = 5_000
            val prime = launch { discovery.prime(true, { _, _, _ -> }) { _, _ -> true } }
            announcing.await()
            prime.cancel()
            release.complete(Unit)
            prime.join()
            assertEquals(listOf("a"), announced)
        } finally {
            release.complete(Unit)
            root.deleteRecursively()
        }
    }

    @Test
    fun oneSecondRetrieveSucceedsOnBackgroundRetry() = runTest {
        val root = createTempDirectory("discovery-slow-retry").toFile()
        try {
            val announced = mutableListOf<String>()
            val discovery = ConversationDiscovery(
                root, null, { it }, onPrimed = { id, _ -> announced += id },
                retryScope = { backgroundScope }, clock = { testScheduler.currentTime },
            )
            val retrieve: suspend (String, Long) -> Boolean = { _, _ ->
                delay(1_000)
                true
            }
            discovery.prime(true, { _, _, _ -> }, retrieve)
            File(root, "a").mkdir()
            check(root.setLastModified(root.lastModified() + 10_000))
            advanceTimeBy(5_000)
            discovery.prime(true, { _, _, _ -> }, retrieve)
            assertEquals(emptyList(), announced)
            advanceTimeBy(60_000)
            val started = testScheduler.currentTime
            discovery.prime(true, { _, _, _ -> }, retrieve)
            assertEquals(started, testScheduler.currentTime)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf("a"), announced)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun timeoutDoesNotStarveNewChatOrDelayNextPass() = runTest {
        val root = createTempDirectory("discovery-failure").toFile()
        try {
            val announced = mutableListOf<String>()
            val discovery = ConversationDiscovery(
                root, null, { it }, onPrimed = { id, _ -> announced += id },
                retryScope = { backgroundScope }, clock = { testScheduler.currentTime },
            )
            val attempts = mutableListOf<String>()
            val retrieve: suspend (String, Long) -> Boolean = { id, _ ->
                attempts += id
                if (id == "a") awaitCancellation()
                true
            }
            discovery.prime(true, { _, _, _ -> }, retrieve)
            File(root, "a").mkdir()
            File(root, "b").mkdir()
            check(root.setLastModified(root.lastModified() + 10_000))
            advanceTimeBy(5_000)
            discovery.prime(true, { _, _, _ -> }, retrieve)
            assertEquals(listOf("a", "b"), attempts)
            assertEquals(listOf("b"), announced)
            assertEquals(5_500L, testScheduler.currentTime)

            advanceTimeBy(60_000)
            discovery.prime(true, { _, _, _ -> }, retrieve)
            assertEquals(65_500L, testScheduler.currentTime)
            runCurrent()
            assertEquals(listOf("a", "b", "a"), attempts)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellingHostStopsRunningAndFutureRetries() = runTest {
        val root = createTempDirectory("discovery-owned-retry").toFile()
        try {
            File(root, "a").mkdir()
            var now = 0L
            var attempts = 0
            var running = false
            val discovery = ConversationDiscovery(root, null, { it }, retryScope = { backgroundScope }) { now }
            val retrieve: suspend (String, Long) -> Boolean = { _, _ ->
                if (++attempts == 1) false else {
                    running = true
                    try {
                        awaitCancellation()
                    } finally {
                        running = false
                    }
                }
            }
            discovery.prime(true, { _, _, _ -> }, retrieve)
            now = 60_000
            discovery.prime(true, { _, _, _ -> }, retrieve)
            runCurrent()
            assertEquals(true, running)
            backgroundScope.cancel()
            runCurrent()
            assertEquals(false, running)
            now += 60_000
            discovery.prime(true, { _, _, _ -> }, retrieve)
            runCurrent()
            assertEquals(2, attempts)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun backoffDoublesAndFolderChangeResetsIt() = runTest {
        val root = createTempDirectory("discovery-retry").toFile()
        try {
            val folder = File(root, "a").apply { mkdir() }
            var now = 0L
            val discovery = ConversationDiscovery(root, null, { it }, retryScope = { backgroundScope }) { now }
            val attempts = mutableListOf<Long>()
            suspend fun pass(at: Long) {
                now = at
                discovery.prime(true, { _, _, _ -> }) { _, _ ->
                    attempts += now
                    false
                 }
                runCurrent()
            }
            pass(0)
            pass(60_000)
            pass(120_000)
            assertEquals(listOf(0L, 60_000L), attempts)
            check(folder.setLastModified(folder.lastModified() + 10_000))
            pass(125_000)
            pass(185_000)
            assertEquals(listOf(0L, 60_000L, 125_000L, 185_000L), attempts)
        } finally {
            root.deleteRecursively()
        }
    }
}
