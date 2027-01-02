package ca.oculair.baken.data.runtime

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.minutes

class TurnMachineReplayTest : AppServerTurnEngineFixture() {
    @Test
    fun generationLossPrecedesChildSuppression() = runTest {
        val moves = listOf(Move.Start, Move.Generation, Move.Child)
        val actual = replay(moves)
        assertTrue(actual.any { "Connection generation superseded" in it })
    }

    @Test
    fun equalIdleDeadlinesKeepRegistrationOrder() = runTest {
        val moves = listOf(Move.Start, Move.Parallel, Move.Call, Move.Idle)
        assertEquals(listOf("0", "1"), idleOrder(replay(moves)))
    }

    @Test
    fun extendedIdleWindowRechecksAtOriginalDeadline() = runTest {
        val moves = listOf(Move.Start, Move.Blip, Move.Parallel, Move.External, Move.Idle)
        assertEquals(listOf("2", "0"), idleOrder(replay(moves)))
    }

    @Test
    fun clearingPausedGateRestoresFullIdleWindow() = runTest {
        val moves = listOf(Move.Start, Move.Ask, Move.Idle, Move.Stop, Move.Blip)
        assertTrue(replay(moves).none { "turn idle for" in it })
    }

    @Test
    fun replayDeterministically() = runTest(timeout = 15.minutes) {
        val count = Integer.getInteger("turn.seeds", 44)
        println("Replay $count seeds")
        repeat(count) { seed ->
            val moves = script(seed)
            try {
                val actual = replay(moves)
                val repeated = replay(moves)
                assertEquals(actual, repeated)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                throw AssertionError("seed=$seed $moves", failure)
            }
        }
    }

    private fun idleOrder(trace: List<String>) = trace.filter { "turn idle for" in it }.map { it.substringBefore(':') }
}
