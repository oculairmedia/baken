package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.effect.Effect

import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.data.turn.TurnMachine
import ca.oculair.baken.data.turn.TurnLeasePhase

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

    private fun replay(seed: Int): List<TurnMachine.Step> {
        val random = Random(seed)
        val slots = mutableMapOf<Int, TurnMachine.State>()
        val started = mutableSetOf<Long>()
        val ended = mutableSetOf<Long>()
        val outcomes = listOf(TurnOutcome.Completed, TurnOutcome.StreamEnded, TurnOutcome.IdleTimedOut)
        return List(500) { tick ->
            val key = random.nextInt(4)
            val current = slots[key]
            val state = if (current == null || restart(current, random)) {
                TurnMachine.State(tick.toLong(), phase = TurnLeasePhase.Streaming).also { started.add(it.token) }
            } else current
            val token = if (random.nextBoolean()) state.token else random.nextLong(500L)
            val event = outcomes.random(random)
            val step = TurnMachine.reduce(state, TurnMachine.Event.Completed(token, event))
            if (state.outcome != null || token != state.token) {
                assertEquals(TurnMachine.Step(state), step)
            } else {
                assertEquals(listOf<Effect>(Effect.StopCollection), step.effects)
                assertEquals(state.copy(outcome = event, phase = TurnLeasePhase.Retiring), step.state)
                assertTrue(ended.add(token))
            }
            slots[key] = step.state
            step
        }.also {
            assertEquals(started - ended, slots.values.filter { it.outcome == null }.map { it.token }.toSet())
        }
    }
    private fun restart(state: TurnMachine.State, random: Random): Boolean = state.outcome != null && random.nextBoolean()
}
