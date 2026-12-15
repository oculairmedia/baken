package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.controller.node.iroh.ServerStartedTurnFixtures.serverStartedTurn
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
        turn.take(2).forEach { node.frames.emit(it) }
        runCurrent()

        node.nowMs += 1.hours.inWholeMilliseconds
        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()
        turn.drop(2).forEach { node.frames.emit(it) }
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
        serverStartedTurn().take(2).forEach { node.frames.emit(it) }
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
        turn.take(2).forEach { node.frames.emit(it) }
        runCurrent()
        advanceTimeBy(SILENCE_CHECK_MS)
        runCurrent()

        node.nowMs += 1.hours.inWholeMilliseconds
        node.frames.emit(turn[2])
        runCurrent()
        advanceTimeBy(SERVER_TURN_SILENCE_MS)
        runCurrent()

        val journal = journalEntries(node.journal)
        assertEquals(1, journal.count { it.kind == "turn_open" })
        assertEquals("turn_closed", journal.last().kind)
    }
}
