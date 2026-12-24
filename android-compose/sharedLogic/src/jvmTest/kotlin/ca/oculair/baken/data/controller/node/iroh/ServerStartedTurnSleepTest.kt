package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.RUN
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.loopStatus
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.serverStartedTurn
import ca.oculair.baken.data.runtime.LoopPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The relay's wall clock jumps during sleep while the scheduler and App Server both stand still. */
class ServerStartedTurnSleepTest {
    @Test
    fun wakingOnTheFirstSilenceTickKeepsTheTailInTheOriginalTurn() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val turn = serverStartedTurn()
        turn.take(3).forEach { node.frames.emit(it) }
        runCurrent()

        node.nowMs += 1.hours.inWholeMilliseconds
        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()
        turn.drop(3).forEach { node.frames.emit(ServerStartedTurnFixtures.onWire(it)) }
        runCurrent()

        val journal = journalEntries(node.journal)
        assertEquals(1, journal.count { it.kind == "turn_open" })
        val closed = journal.single { it.kind == "turn_closed" }
        assertEquals("true", closed.payload?.get("terminal_observed").toString())
        val expected = listOf("user_message", "assistant_message", "usage_statistics", "stop_reason")
        assertEquals(expected, journal.deltaKinds(closed.turn))
        assertEquals(expected, viewer.kinds())
    }

    @Test
    fun theTurnStillTimesOutAfterItsRemainingAwakeTime() = runTest {
        val node = startedTurnNode { emptySet() }
        serverStartedTurn().take(3).forEach { node.frames.emit(it) }
        runCurrent()
        advanceTimeBy(SERVER_TURN_SILENCE_MS - 2 * SILENCE_CHECK_MS)
        runCurrent()

        node.nowMs += 1.hours.inWholeMilliseconds
        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()
        assertEquals("stream_delta", journalEntries(node.journal).last().kind)

        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()
        val closed = journalEntries(node.journal).last()
        assertEquals("turn_closed", closed.kind)
        assertEquals("false", closed.payload?.get("terminal_observed").toString())
    }

    @Test
    fun aFrameThatBeatTheWakeTimerDoesNotGainAnExtraHourOfSilence() = runTest {
        val node = startedTurnNode { emptySet() }
        val turn = serverStartedTurn()
        turn.take(3).forEach { node.frames.emit(it) }
        runCurrent()
        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()

        node.nowMs += 1.hours.inWholeMilliseconds
        node.frames.emit(turn[3])
        runCurrent()
        advanceTimeBy(SERVER_TURN_SILENCE_MS)
        runCurrent()

        val journal = journalEntries(node.journal)
        assertEquals(1, journal.count { it.kind == "turn_open" })
        assertEquals("turn_closed", journal.last().kind)
    }

    @Test
    fun aLoopStatusNamingTheRunThatBeatTheWakeTimerKeepsTheOriginalTurn() = runTest {
        val node = startedTurnNode { emptySet() }
        val turn = serverStartedTurn()
        turn.take(3).forEach { node.frames.emit(it) }
        runCurrent()

        node.nowMs += 1.hours.inWholeMilliseconds
        node.frames.emit(decode(loopStatus(LoopPhase.ProcessingResponse, listOf(RUN))))
        runCurrent()
        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()
        turn.drop(3).forEach { node.frames.emit(ServerStartedTurnFixtures.onWire(it)) }
        runCurrent()

        val journal = journalEntries(node.journal)
        assertEquals(1, journal.count { it.kind == "turn_open" }, "${journal.map { it.kind }}")
        assertEquals("true", journal.single { it.kind == "turn_closed" }.payload?.get("terminal_observed").toString())
    }

    @Test
    fun aFrameJustBeforeSleepAfterALateTickStillCountsAsPreSleep() = runTest {
        val node = startedTurnNode { emptySet() }
        val turn = serverStartedTurn()
        turn.take(3).forEach { node.frames.emit(it) }
        runCurrent()

        // The first tick is due at 30 s but has not run yet when a frame arrives at 30.001 s and the machine sleeps.
        node.nowMs += SILENCE_CHECK_MS + 1
        node.frames.emit(turn[3])
        runCurrent()
        node.nowMs += 1.hours.inWholeMilliseconds
        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()
        turn.drop(4).forEach { node.frames.emit(it) }
        runCurrent()

        val journal = journalEntries(node.journal)
        assertEquals(1, journal.count { it.kind == "turn_open" }, "${journal.map { it.kind }}")
        assertEquals("true", journal.single { it.kind == "turn_closed" }.payload?.get("terminal_observed").toString())
    }
}
