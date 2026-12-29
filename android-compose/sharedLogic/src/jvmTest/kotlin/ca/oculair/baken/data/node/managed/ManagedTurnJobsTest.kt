package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.scratch.unusedCore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ManagedTurnJobsTest {
    private val own = "aa".repeat(32)
    private val remote = "bb".repeat(32)
    private val agent = AgentId("agent")

    @Test fun fetchOutcomes() = runTest {
        assertEquals("refused: agent is here", fetchManagedAgent(core(own) { error("must not send") }, own, agent))
        assertEquals("epoch=8\nok", fetchManagedAgent(core { 8uL }, own, agent))
        assertEquals("refused: holder not reachable", fetchManagedAgent(core { throw CoreException.HolderNotReachable() }, own, agent))
        assertEquals("refused: timed out, the move may still happen",
            fetchManagedAgent(core { throw CoreException.MoveRequestTimedOut() }, own, agent))
        assertEquals("refused: wrong epoch", fetchManagedAgent(core { throw CoreException.Refused("wrong epoch") }, own, agent))
    }

    @Test fun jobsPollOnceAndStopWithOutstandingFetch() = runTest {
        val jobs = ManagedTurnJobs(this)
        val answer = CompletableDeferred<String>()
        val fetchEnded = CompletableDeferred<Unit>()
        assertEquals("started 1\nok", jobs.start(ManagedOperation.ASK) { answer.await() })
        assertEquals("started 2\nok", jobs.start(ManagedOperation.FETCH) {
            try { CompletableDeferred<String>().await() } finally { fetchEnded.complete(Unit) }
        })
        assertEquals("refused: busy", jobs.start(ManagedOperation.ASK) { error("busy") })
        assertEquals("running\nok", jobs.result(1))
        assertEquals("running\nok", jobs.result(2))
        answer.complete("hello\nok")
        testScheduler.runCurrent()
        assertEquals("hello\nok", jobs.result(1))
        assertEquals("refused: unknown result", jobs.result(1))
        assertEquals("started 3\nok", jobs.start(ManagedOperation.ASK) { "kept\nok" })
        testScheduler.runCurrent()
        assertEquals("stopped waiting; remote requests are not cancelled\nok", jobs.stop())
        assertEquals("kept\nok", jobs.result(3))
        assertTrue(fetchEnded.isCompleted)
    }

    @Test fun unexpectedFailureStaysAnAnswer() = runTest {
        val jobs = ManagedTurnJobs(this)
        jobs.start(ManagedOperation.ASK) { error("private detail") }
        testScheduler.runCurrent()
        assertEquals("refused: operation failed, outcome unknown", jobs.result(1))
        assertEquals("started 2\nok", jobs.start(ManagedOperation.ASK) { "later\nok" })
    }

    private fun core(holder: String = remote, move: () -> ULong) = object : CoreNodeHandle by unusedCore() {
        override suspend fun placement(agent: AgentId) =
            PlacementStatus(agent.value, holder, 7uL, holder, "active", null, "not_holder", 1uL)
        override suspend fun requestMove(agent: AgentId, target: CoreNodeId): ULong {
            assertEquals(this@ManagedTurnJobsTest.agent, agent)
            assertEquals(own, target.hex)
            return move()
        }
    }
}
