package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.data.runtime.settle.TurnReducer

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TurnReducerTest {
    @Test
    fun seededCollectorReplay() {
        repeat(100) { seed ->
            println("turn replay seed=$seed")
            assertEquals(replay(seed), replay(seed))
        }
    }

    private fun replay(seed: Int): List<TurnReducer.Step<TurnOutcome>> {
        val random = Random(seed)
        val slots = mutableMapOf<Int, TurnReducer.State<TurnOutcome>>()
        val started = mutableSetOf<Long>()
        val ended = mutableSetOf<Long>()
        val outcomes = listOf(TurnOutcome.Completed, TurnOutcome.StreamEnded, TurnOutcome.IdleTimedOut)
        return List(500) { tick ->
            val key = random.nextInt(4)
            val current = slots[key]
            val state = if (current == null || (current.outcome != null && random.nextBoolean())) {
                TurnReducer.State<TurnOutcome>(tick.toLong()).also { started.add(it.token) }
            } else current
            val token = if (random.nextBoolean()) state.token else random.nextLong(500L)
            val event = outcomes.random(random)
            val step = TurnReducer.reduce(state, token, event, tick.toLong())
            if (state.outcome != null || token != state.token) {
                assertEquals(TurnReducer.Step(state), step)
            } else {
                assertEquals(TurnReducer.StopCollection(token, tick.toLong()), step.effect)
                assertEquals(state.copy(outcome = event), step.state)
                assertTrue(ended.add(token))
            }
            slots[key] = step.state
            step
        }.also {
            assertEquals(started - ended, slots.values.filter { it.outcome == null }.map { it.token }.toSet())
        }
    }
}
