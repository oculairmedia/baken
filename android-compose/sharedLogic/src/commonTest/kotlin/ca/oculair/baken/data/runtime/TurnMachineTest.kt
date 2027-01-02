package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.Event
import ca.oculair.baken.data.runtime.TurnMachine.State
import kotlin.test.Test
import kotlin.test.assertEquals

class TurnMachineTest {
    private val active = TurnMachine.reduce(State(), Event.Start(1, 2)).state

    @Test
    fun admissionRejectsOverlap() {
        val step = TurnMachine.reduce(active, Event.Start(2, 2))
        assertEquals(active, step.state)
        assertEquals(listOf<Effect>(Effect.Busy), step.effects)
    }

    @Test
    fun foreignBindingCannotReplaceOwnedRun() {
        val owned = TurnMachine.reduce(active, Event.Bound(1, "a")).state
        assertEquals(owned, TurnMachine.reduce(owned, Event.Bound(1, "b")).state)
    }

    @Test
    fun abortReplyTable() {
        val stopping = TurnMachine.reduce(active, Event.Stop(1, null)).state
        val flags = listOf(false, true)
        for (named in flags) for (success in flags) for (aborted in flags) {
            val effects = TurnMachine.reduce(stopping, Event.Aborted(1, named, success, aborted)).effects
            assertEquals(success && (!named || aborted), Effect.SettleAbort in effects)
            assertEquals(success && aborted, Effect.ClearApprovals in effects)
        }
    }

    @Test
    fun idlePausedByApproval() {
        val held = TurnMachine.reduce(active, Event.Approval(1, "a", "tool")).state
        assertEquals(held, TurnMachine.reduce(held, Event.Idle(1)).state)
        val clear = TurnMachine.reduce(held, Event.Approval(1, "a", null)).state
        assertEquals<TurnOutcome?>(TurnOutcome.IdleTimedOut, TurnMachine.reduce(clear, Event.Idle(1)).state.outcome)
    }

    @Test
    fun terminalFirstWins() {
        val outcomes = listOf(TurnOutcome.Completed, TurnOutcome.StreamEnded, TurnOutcome.IdleTimedOut)
        for (first in outcomes) for (second in outcomes) {
            val done = TurnMachine.reduce(active, Event.End(1, first))
            assertEquals(listOf<Effect>(Effect.StopCollection), done.effects)
            assertEquals(TurnMachine.Step(done.state), TurnMachine.reduce(done.state, Event.End(1, second)))
        }
    }

    @Test
    fun staleReleaseCannotEndNextLease() {
        val released = TurnMachine.reduce(active, Event.Release(1)).state
        val next = TurnMachine.reduce(released, Event.Start(2, 3)).state
        assertEquals(TurnMachine.Step(next), TurnMachine.reduce(next, Event.Release(1)))
    }
}
