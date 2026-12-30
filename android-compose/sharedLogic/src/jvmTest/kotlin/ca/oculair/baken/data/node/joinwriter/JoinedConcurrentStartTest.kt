package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class JoinedConcurrentStartTest {
    @Test
    fun moveWaitsForRejectedChild(): Unit = withStart { run ->
        run.move()
        run.session.refreshPlacements { emptyList() }
        run.session.tick()
        assertEquals(1, run.starts.get())
        assertEquals(0, run.session.snapshot().launchFailures)
    }

    @Test
    fun staleRowsCannotResolveDrainedMove(): Unit = withStart { run ->
        run.move()
        run.session.observe(listOf(row("a"), row("b")))
        assertEquals(1, run.starts.get())
        run.session.refreshPlacements { listOf(row("b")) }
        run.session.tick()
        assertEquals(2, run.starts.get())
    }

    @Test
    fun siblingStartsAfterMoveResolves(): Unit = withStart { run ->
        run.move()
        run.session.refreshPlacements { listOf(row("b")) }
        run.session.tick()
        assertEquals(2, run.starts.get())
        assertTrue(run.session.snapshot().childRunning)
    }

    @Test
    fun placementLossRejectsStart(): Unit = withStart { run ->
        run.worker.submit { run.session.observe(emptyList()) }.get(5, SECONDS)
        run.finish()
        run.session.tick()
        run.assertStopped()
        assertEquals(1, run.starts.get())
    }

    @Test
    fun closeWaitsForBlockedStart(): Unit = withStart { run ->
        val closing = CountDownLatch(1)
        val stop = run.worker.submit {
            closing.countDown()
            run.session.close()
        }
        closing.awaitSignal()
        assertFalse(stop.isDone)
        run.finish()
        stop.get(5, SECONDS)
        run.assertStopped()
        assertEquals(0, run.session.snapshot().launchFailures)
    }

    @Test
    fun concurrentTicksAndSnapshotDoNotWaitForStart(): Unit = withStart { run ->
        run.worker.submit {
            val facts = run.session.snapshot()
            assertTrue(facts.childStarting)
            assertFalse(facts.childRunning)
            repeat(2) { run.session.tick() }
        }.get(5, SECONDS)
        run.finish()
        assertEquals(1, run.starts.get())
        assertTrue(run.session.snapshot().childRunning)
    }

    private fun withStart(test: suspend (BlockedStart) -> Unit): Unit = runBlocking {
        BlockedStart().use {
            it.entered.awaitSignal()
            test(it)
        }
    }

    private class BlockedStart : AutoCloseable {
        val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)
        private val firstClosed = CountDownLatch(1)
        private val fencing = CountDownLatch(1)
        private val registry = TurnLedgerRegistry()
        val worker = Executors.newFixedThreadPool(3)
        val starts = AtomicInteger()
        val session = JoinedSession(JoinedWriter("fake", { true }, { true }, { true }) {
            if (starts.incrementAndGet() == 1) {
                entered.countDown()
                release.awaitSignal()
                AutoCloseable { firstClosed.countDown() }
            } else AutoCloseable {}
        })
        private val starter = session.run {
            bindPlacements(registry, SELF) { fencing.countDown(); false }
            onActive()
            worker.submit { observe(listOf(row("a"), row("b"))) }
        }

        fun move() {
            val stopped = worker.submit { registry.stopBeforeCheckpoint(AgentId("a")) }
            fencing.awaitSignal()
            assertFalse(worker.submit<Boolean> { session.snapshot().receiptCurrent }.get(5, SECONDS))
            assertFalse(stopped.isDone)
            finish()
            stopped.get(5, SECONDS)
            assertStopped()
        }

        fun finish() {
            release.countDown()
            starter.get(5, SECONDS)
        }

        fun assertStopped() {
            firstClosed.awaitSignal()
            val facts = session.snapshot()
            assertFalse(facts.childRunning)
            assertFalse(facts.childStarting)
        }

        override fun close() {
            release.countDown()
            try {
                session.close()
            } finally {
                worker.shutdownNow()
            }
        }
    }

    private companion object {
        val SELF = "aa".repeat(32)

        fun row(id: String) = LocalPlacement(id, id, SELF, 1uL, SELF, "active", null, "active", false, false)

        fun CountDownLatch.awaitSignal() = check(await(5, SECONDS))
    }
}
