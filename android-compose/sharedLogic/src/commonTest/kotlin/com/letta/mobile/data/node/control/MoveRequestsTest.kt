package com.letta.mobile.data.node.control

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MoveRequestsTest {
    private val toB = MoveRequest("agent", "b")
    private val toC = MoveRequest("agent", "c")

    @Test
    fun aMoveWhoseScopeEndedBeforeItRanIsDroppedAndTheNextRequestStartsAfresh() = runTest {
        val moves = MoveRequests<String, Int>()
        val ended = CoroutineScope(Job()).apply { cancel() }
        assertFailsWith<IllegalStateException> { moves.join("node", toB, ended) { 1 } }
        var started = 0
        assertEquals(2, moves.join("node", toB, backgroundScope) { started++; 2 }, "no recursion on the dead entry")
        assertEquals(1, started)
    }

    @Test
    fun aJoinerOutlivesTheStarterThatWentAwayAndAnotherTargetIsBusy() = runTest {
        val moves = MoveRequests<String, Int>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val starter = async(start = CoroutineStart.UNDISPATCHED) { moves.join("node", toB, backgroundScope) { gate.await(); 7 } }
        runCurrent()
        val joiner = async(start = CoroutineStart.UNDISPATCHED) { moves.join("node", toB, backgroundScope) { error("not twice") } }
        assertEquals(
            "busy",
            assertFailsWith<MoveRefusedException> { moves.join("node", toC, backgroundScope) { 0 } }.code,
        )
        starter.cancel()
        gate.complete(Unit)
        assertEquals(7, joiner.await(), "the move is owned by its scope, not by the caller that went away")
        assertTrue(starter.isCancelled)
    }
}
