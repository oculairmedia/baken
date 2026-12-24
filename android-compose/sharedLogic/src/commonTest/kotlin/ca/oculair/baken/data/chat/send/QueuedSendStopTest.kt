package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.chat.stop.RunningReplyStop
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Stop, Send now and a refusal by the own ending turn, against the scripted transport. */
@OptIn(ExperimentalCoroutinesApi::class)
class QueuedSendStopTest {
    @Test
    fun acceptedExactStopHoldsAcrossTerminalAndResumeSendsOnce() = runTest {
        for (terminalFirst in listOf(false, true)) {
            val rig = rig(busy = true)
            rig.enqueue("a")
            val settle = rig.driver.holdForStop(QUEUED_SEND_CONVERSATION)
            if (terminalFirst) rig.finishTurn()
            settle(true)
            if (!terminalFirst) rig.finishTurn()
            assertTrue(rig.turns.dispatched.isEmpty())
            rig.driver.resume(QUEUED_SEND_CONVERSATION)
            advanceUntilIdle()
            assertEquals(listOf("a"), rig.turns.dispatched)
        }
    }

    @Test
    fun refusedExactStopReleasesOnlyItsOwnHold() = runTest {
        for (alreadyPaused in listOf(false, true)) {
            val rig = rig(busy = true)
            rig.enqueue("a")
            if (alreadyPaused) rig.driver.onStopped(QUEUED_SEND_CONVERSATION)
            val settle = rig.driver.holdForStop(QUEUED_SEND_CONVERSATION)
            rig.finishTurn()
            assertTrue(rig.turns.dispatched.isEmpty())
            settle(false)
            assertEquals(alreadyPaused, rig.queue.isPaused(QUEUED_SEND_CONVERSATION))
            assertEquals(if (alreadyPaused) emptyList() else listOf("a"), rig.turns.dispatched)
        }
    }

    @Test
    fun aSendRefusedByTheOwnEndingTurnRetriesAtOnce() = runTest {
        val rig = rig(busy = false)
        rig.holdForOtherClient("a", ownTurnEnding = true)
        advanceTimeBy(99)
        runCurrent()
        assertTrue(rig.turns.attempts.isEmpty())
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf("a"), rig.turns.dispatched)
        advanceUntilIdle()
        assertEquals(1, rig.turns.attempts.size)
    }

    @Test
    fun aThirdRefusalByTheEndingTurnFallsBackToTheOrdinaryWait() = runTest {
        val rig = rig(busy = false)
        for (waitMs in listOf(100L, 200L, 400L, QUEUED_SEND_HOLD_MS)) {
            rig.turns.busy = false
            rig.holdForOtherClient("a", ownTurnEnding = true)
            val before = rig.turns.attempts.size
            advanceTimeBy(waitMs - 1)
            runCurrent()
            assertEquals(before, rig.turns.attempts.size, "not before $waitMs ms")
            advanceTimeBy(2)
            runCurrent()
            assertEquals(before + 1, rig.turns.attempts.size, "after $waitMs ms")
        }
    }

    @Test
    fun removingAMessageDuringTheShortWaitSendsNothing() = runTest {
        val rig = rig(busy = false)
        rig.holdForOtherClient("a", ownTurnEnding = true)
        rig.driver.cancel(QueuedSendId("otid-a"))
        advanceUntilIdle()
        assertTrue(rig.turns.attempts.isEmpty())
    }

    @Test
    fun aSecondSendNowWhileTheFirstIsStoppingSendsOnce() = runTest {
        val rig = rig(busy = true)
        rig.enqueue("a")
        val gate = CompletableDeferred<Unit>()
        rig.turns.stopGate = gate
        val first = backgroundScope.async { rig.driver.sendNow(QueuedSendId("otid-a")) }
        runCurrent()
        assertFalse(rig.driver.sendNow(QueuedSendId("otid-a")))
        rig.finishTurn()
        gate.complete(Unit)
        assertTrue(first.await())
        advanceUntilIdle()
        assertEquals(listOf(QUEUED_SEND_CONVERSATION), rig.turns.aborted)
        assertEquals(listOf("a"), rig.turns.dispatched)
    }

    @Test
    fun aRefusedSendNowKeepsTheMessageAndReportsOnce() = runTest {
        val rig = rig(busy = true)
        rig.enqueue("a")
        rig.turns.stopAnswer = RunningReplyStop.Refused
        rig.driver.sendNow(QueuedSendId("otid-a"))
        assertEquals(listOf("a"), rig.queuedTexts())
        assertEquals(listOf(QUEUED_SEND_CONVERSATION), rig.turns.refusals)
        assertTrue(rig.turns.attempts.isEmpty())
    }
}
