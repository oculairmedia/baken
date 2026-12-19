package ca.oculair.baken.data.controller.reconnect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class WallClockJumpSuspendSignalTest {
    @Test
    fun theExitWatcherSeesTheSameWakeBeforeAndAfterTheTick() = runTest {
        var slept = 0L
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime + slept)
        }
        val signal = WallClockJumpSuspendSignal(clock)
        val collector = backgroundScope.launch { signal.events().collect {} }
        runCurrent()
        advanceTimeBy(10.seconds)
        runCurrent()
        val lastAwake = clock.now().toEpochMilliseconds()
        assertNull(signal.wakeWindow.at(lastAwake))

        slept = 10.minutes.inWholeMilliseconds
        val exitAt = clock.now().toEpochMilliseconds()
        assertEquals(lastAwake, signal.wakeWindow.at(exitAt))
        advanceTimeBy(WallClockJumpSuspendSignal.DEFAULT_TICK)
        runCurrent()
        assertEquals(lastAwake, signal.wakeWindow.at(exitAt), "the ticker acquired the lock before the exit watcher")
        assertEquals(lastAwake, signal.wakeWindow.at(clock.now().toEpochMilliseconds()))

        advanceTimeBy(61.seconds)
        runCurrent()
        assertNull(signal.wakeWindow.at(clock.now().toEpochMilliseconds()))
        collector.cancelAndJoin()
        slept += 10.minutes.inWholeMilliseconds
        assertNull(signal.wakeWindow.at(clock.now().toEpochMilliseconds()), "an inactive ticker cannot witness sleep")
    }

    @Test
    fun theLastCollectorClearsEvenARecentWake() = runTest {
        val window = WakeWindow(25.seconds)
        window.start(10)
        window.start(20)
        window.tick(60_000)
        window.stop()
        assertEquals(10L, window.at(60_001))
        window.stop()
        assertNull(window.at(60_001))
        window.start(60_002)
        assertNull(window.at(60_003))
    }

    @Test
    fun aWallClockJumpBetweenTicksReadsAsSleepAndWake() = runTest {
        var slept = 0L
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime + slept)
        }
        val events = mutableListOf<SuspendEvent>()
        backgroundScope.launch { WallClockJumpSuspendSignal(clock).events().collect { events += it } }
        runCurrent()

        advanceTimeBy(30.seconds)
        runCurrent()
        assertEquals(emptyList(), events, "ordinary ticks are not a sleep")

        // The machine slept for ten minutes: no tick ran, then the wall clock leapt forward.
        slept += 10.minutes.inWholeMilliseconds
        advanceTimeBy(WallClockJumpSuspendSignal.DEFAULT_TICK)
        runCurrent()

        assertEquals(listOf(SuspendEvent.Suspended, SuspendEvent.Resumed(10.minutes.inWholeMilliseconds)), events)
    }

    @Test
    fun aSmallSchedulingHiccupIsNotASleep() = runTest {
        var drift = 0L
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime + drift)
        }
        val events = mutableListOf<SuspendEvent>()
        backgroundScope.launch { WallClockJumpSuspendSignal(clock).events().collect { events += it } }
        runCurrent()

        drift += 3_000
        advanceTimeBy(WallClockJumpSuspendSignal.DEFAULT_TICK)
        runCurrent()

        assertEquals(emptyList(), events)
    }
}
