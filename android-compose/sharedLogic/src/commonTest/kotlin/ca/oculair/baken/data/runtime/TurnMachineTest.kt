package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine
import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.data.turn.TurnMachine.Effect
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.TurnMachine.Kind
import ca.oculair.baken.data.turn.TurnMachine.Policy
import ca.oculair.baken.data.turn.TurnMachine.Received
import ca.oculair.baken.data.turn.TurnMachine.Timer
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
        val owned = TurnMachine.reduce(active, Event.Frame(1, Received(Kind.Delta, 2, runId = "a"), 0)).state
        val foreign = Event.Frame(1, Received(Kind.Delta, 2, runId = "b"), 1)
        assertEquals(TurnMachine.Step(owned, listOf(Effect.Skip("foreign_run"))), TurnMachine.reduce(owned, foreign))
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
        val held = TurnMachine.reduce(active.copy(policy = Policy(idleMs = 1)), approval(Kind.ApprovalRequest)).state
        assertEquals(held, TurnMachine.reduce(held, Event.TimerFired(1, Timer.Idle, 2)).state)
        val clear = TurnMachine.reduce(held, approval(Kind.ApprovalResponse)).state
        assertEquals<TurnOutcome?>(TurnOutcome.IdleTimedOut, TurnMachine.reduce(clear, Event.TimerFired(1, Timer.Idle, 2)).state.outcome)
    }

    private fun approval(kind: Kind) = Event.Frame(1, Received(kind, 2, toolId = "tool", requestId = "a"), 1)

    @Test
    fun terminalFirstWins() {
        val outcomes = listOf(Event.Frame(1, Received(Kind.TurnFinished, 2), 0), Event.StreamClosed(1))
        for (first in outcomes) for (second in outcomes) {
            val done = TurnMachine.reduce(active, first)
            assertEquals(1, done.effects.count { it == Effect.StopCollection })
            val late = TurnMachine.reduce(done.state, second)
            assertEquals(done.state, late.state)
            assertEquals(0, late.effects.count { it !is Effect.Skip })
        }
    }

    @Test
    fun staleReleaseCannotEndNextLease() {
        val released = TurnMachine.reduce(active, Event.Release(1)).state
        val next = TurnMachine.reduce(released, Event.Start(2, 3)).state
        assertEquals(TurnMachine.Step(next), TurnMachine.reduce(next, Event.Release(1)))
    }
}
