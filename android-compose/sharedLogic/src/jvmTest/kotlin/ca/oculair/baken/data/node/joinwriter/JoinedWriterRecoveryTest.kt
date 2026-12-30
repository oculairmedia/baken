package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JoinedWriterRecoveryTest {
    @Test
    fun failedLaunchAndChildExitAreRetriedWithBackoff(): Unit {
        var now = 0L
        var attempts = 0
        var child: Child? = null
        val writer = JoinedWriter("fake", { true }, { true }, { true }) {
            check(child?.isAlive != true) { "overlapping children" }
            check(++attempts != 1) { "first launch fails" }
            Child().also { child = it }
        }
        val session = JoinedSession(writer) { now }
        val self = "aa".repeat(32)
        session.bindPlacements(TurnLedgerRegistry(), self)
        session.onActive()
        session.observe(listOf(LocalPlacement("a", "a", self, 1uL, self, "active", null, "active", false, false)))
        assertEquals(1, session.snapshot().launchFailures)
        now = 249
        session.tick()
        assertEquals(1, attempts)
        now = 250
        session.tick()
        assertTrue(session.snapshot().childRunning)
        checkNotNull(child).close()
        session.tick()
        assertFalse(session.snapshot().childRunning)
        assertEquals(2, session.snapshot().launchFailures)
        now = 749
        session.tick()
        assertEquals(2, attempts)
        now = 750
        session.tick()
        assertTrue(session.snapshot().childRunning)
        assertEquals(3, attempts)
        session.close()
    }

    @Test
    fun failedCloseKeepsOwnershipAndRetriesAfterBackoff(): Unit {
        var now = 0L
        var closes = 0
        val self = "aa".repeat(32)
        val row = LocalPlacement("a", "a", self, 1uL, self, "active", null, "active", false, false)
        val session = JoinedSession(JoinedWriter("fake", { true }, { true }, { true }) {
            AutoCloseable { check(++closes > 1) }
        }) { now }
        session.bindPlacements(TurnLedgerRegistry(), self)
        session.onActive()
        session.observe(listOf(row))
        session.observe(emptyList())
        assertTrue(session.snapshot().childRunning)
        assertEquals(1, session.snapshot().launchFailures)
        now = 249
        session.tick()
        assertEquals(1, closes)
        now = 250
        session.tick()
        assertEquals(2, closes)
        assertFalse(session.snapshot().childRunning)
        session.close()
    }

    @Test
    fun slowMoveStopDoesNotBlockSnapshotOrRestartWriter(): Unit {
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        var starts = 0
        val registry = TurnLedgerRegistry()
        val session = JoinedSession(JoinedWriter("fake", { true }, { true }, { true }) {
            starts++
            AutoCloseable {
                closing.countDown()
                check(release.await(5, SECONDS))
            }
        })
        val self = "aa".repeat(32)
        val rows = listOf(LocalPlacement("a", "a", self, 1uL, self, "active", null, "active", false, false))
        session.bindPlacements(registry, self)
        session.onActive()
        session.observe(rows)
        try {
            val stop = worker.submit { registry.stopBeforeCheckpoint(AgentId("a")) }
            assertTrue(closing.await(5, SECONDS))
            session.observe(rows)
            assertTrue(session.snapshot().childRunning)
            assertEquals(1, starts)
            release.countDown()
            stop.get(5, SECONDS)
            assertFalse(session.snapshot().childRunning)
        } finally {
            release.countDown()
            worker.shutdownNow()
            session.close()
        }
    }

    private class Child : JoinedChild {
        override var isAlive = true
        override fun close() {
            isAlive = false
        }
    }
}
