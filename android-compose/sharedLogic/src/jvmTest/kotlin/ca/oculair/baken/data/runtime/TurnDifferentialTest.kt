package ca.oculair.baken.data.runtime

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class TurnDifferentialTest : AppServerTurnEngineFixture() {
    @Test
    fun generationLossPrecedesChildSuppression() = runTest {
        val moves = listOf(Move.Start, Move.Generation, Move.Child)
        val actual = replay(moves, legacy = false)
        check(actual.any { "Connection generation superseded" in it })
        check(actual == replay(moves, legacy = true))
    }

    @Test
    fun equalIdleDeadlinesKeepRegistrationOrder() = runTest {
        val moves = listOf(Move.Start, Move.Parallel, Move.Call, Move.Idle)
        check(replay(moves, legacy = true) == replay(moves, legacy = false))
    }

    @Test
    fun extendedIdleWindowRechecksAtOriginalDeadline() = runTest {
        val moves = listOf(Move.Start, Move.Blip, Move.Parallel, Move.External, Move.Idle)
        check(replay(moves, legacy = true) == replay(moves, legacy = false))
    }

    @Test
    fun clearingPausedGateRestoresFullIdleWindow() = runTest {
        val moves = listOf(Move.Start, Move.Ask, Move.Idle, Move.Stop, Move.Blip)
        check(replay(moves, legacy = true) == replay(moves, legacy = false))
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
                check(expected == actual) { difference(expected, actual) }
                val repeated = replay(moves, legacy = false)
                check(actual == repeated) { difference(actual, repeated) }
            } catch (failure: Throwable) {
                throw AssertionError("seed=$seed $moves", failure)
            }
        }
    }

    private fun difference(a: List<String>, b: List<String>): String {
        val i = (0 until maxOf(a.size, b.size)).first { a.getOrNull(it) != b.getOrNull(it) }
        return "at $i after ${a.take(i).lastOrNull()}: ${a.getOrNull(i)} vs ${b.getOrNull(i)}"
    }
}
