package ca.oculair.baken.data.runtime

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.minutes

class TurnDifferentialTest : AppServerTurnEngineFixture() {
    @Test
    fun generationLossPrecedesChildSuppression() = runTest {
        val moves = listOf(Move.Start, Move.Generation, Move.Child)
        val actual = replay(moves, legacy = false)
        assertTrue(actual.any { "Connection generation superseded" in it })
        assertEquals(replay(moves, legacy = true), actual)
    }

    @Test
    fun equalIdleDeadlinesKeepRegistrationOrder() = runTest {
        val moves = listOf(Move.Start, Move.Parallel, Move.Call, Move.Idle)
        assertEquals(replay(moves, legacy = true), replay(moves, legacy = false))
    }

    @Test
    fun extendedIdleWindowRechecksAtOriginalDeadline() = runTest {
        val moves = listOf(Move.Start, Move.Blip, Move.Parallel, Move.External, Move.Idle)
        assertEquals(replay(moves, legacy = true), replay(moves, legacy = false))
    }

    @Test
    fun clearingPausedGateRestoresFullIdleWindow() = runTest {
        val moves = listOf(Move.Start, Move.Ask, Move.Idle, Move.Stop, Move.Blip)
        assertEquals(replay(moves, legacy = true), replay(moves, legacy = false))
    }

    @Test
    fun replayBothEngines() = runTest(timeout = 15.minutes) {
        val count = Integer.getInteger("turn.seeds", 44)
        println("Replay $count seeds")
        repeat(count) { seed ->
            val moves = script(seed)
            try {
                val expected = replay(moves, legacy = true)
                val actual = replay(moves, legacy = false)
                assertEquals(expected, actual)
                val repeated = replay(moves, legacy = false)
                assertEquals(actual, repeated)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                throw AssertionError("seed=$seed $moves", failure)
            }
        }
    }
}
