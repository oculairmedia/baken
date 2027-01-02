package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine
import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnMachine.State
import ca.oculair.baken.data.turn.effect.Kind
import ca.oculair.baken.data.turn.TurnMachine.Policy
import ca.oculair.baken.data.turn.effect.Received
import ca.oculair.baken.data.turn.effect.Timer
import ca.oculair.baken.data.turn.TurnLeasePhase
import ca.oculair.baken.data.turn.abortEffects
import kotlin.test.Test
import kotlin.test.assertEquals

class TurnMachineTest {
    private val owner = TurnMachine.Owner("rt", "a", "c", 1, null, null, null)
    private val active = TurnMachine.reduce(State(), Event.AcquireLease(1, 2, owner)).state

    @Test
    fun admissionRejectsOverlap() {
        val step = TurnMachine.reduce(active, Event.AcquireLease(2, 2, owner))
        assertEquals(active, step.state)
        assertEquals(listOf<Effect>(Effect.Busy), step.effects)
    }

    @Test
    fun abortReplyTable() {
        val flags = listOf(false, true)
        for (named in flags) for (success in flags) for (aborted in flags) {
            val effects = abortEffects(named, success, aborted)
            assertEquals(success && (!named || aborted), Effect.SettleAbort in effects)
            assertEquals(success && aborted, Effect.ClearApprovals in effects)
        }
    }

    @Test
    fun terminalFirstWins() {
        val outcomes = listOf(Event.Completed(1, TurnOutcome.Completed), Event.StreamClosed(1))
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
        val next = TurnMachine.reduce(released, Event.AcquireLease(2, 3, owner)).state
        assertEquals(TurnMachine.Step(next), TurnMachine.reduce(next, Event.Release(1)))
    }

    @Test
    fun retirementRequiresMatchingPhaseAndToken() {
        val held = active.copy(phase = TurnLeasePhase.Streaming)
        val stale = Event.Retire(2, held.phase)
        val wrong = Event.Retire(1, TurnLeasePhase.Queued)
        for (event in listOf(stale, wrong)) assertEquals(TurnMachine.Step(held), TurnMachine.reduce(held, event))
        val retiring = TurnMachine.reduce(held, Event.Retire(1, held.phase))
        assertEquals(listOf<Effect>(Effect.Retired), retiring.effects)
        assertEquals(TurnLeasePhase.Retiring, retiring.state.phase)
        assertEquals(TurnMachine.Step(retiring.state), TurnMachine.reduce(retiring.state, Event.Retire(1, retiring.state.phase)))
    }

    @Test
    fun terminalNotesMergeOnlyPresentFields() {
        val owner = TurnMachine.Owner("rt", "a", "c", 1, null, null, null)
        val acquired = TurnMachine.reduce(State(), Event.AcquireLease(1, 1, owner))
        assertEquals(listOf<Effect>(Effect.Acquire), acquired.effects)
        assertEquals(listOf<Effect>(Effect.Busy), TurnMachine.reduce(acquired.state, Event.AcquireLease(2, 2, owner)).effects)
        val note = Event.TerminalNoted(1, "Failed", "stream", 3, 4, null)
        val observed = TurnMachine.reduce(acquired.state, note).state
        val merged = TurnMachine.reduce(observed, Event.TerminalNoted(1, null, null, 5, null, true)).state
        assertEquals("Failed", merged.owner?.lastTerminal)
        assertEquals(4L, merged.owner?.lastTerminalSeq)
        assertEquals(true, merged.owner?.lastTerminalScopeMatched)
        assertEquals(merged, TurnMachine.reduce(merged, note.copy(token = 2)).state)
    }

    @Test
    fun timerKeepsEarlierWakeupAndRechecksWhenPaused() {
        val idle = TurnMachine.reduce(active, Event.Collect(1, Policy(idleMs = 10), 0)).state
        val progress = TurnMachine.reduce(idle, Event.Frame(1, Received(Kind.Delta, 2), 2))
        assertEquals(0, progress.effects.filterIsInstance<Effect.StartTimer>().size)
        val fired = Event.TimerFired(1, Timer.Idle, 12)
        for (event in listOf(fired.copy(queued = true), fired.copy(approvals = true))) {
            assertEquals(22L, TurnMachine.reduce(progress.state, event).state.deadlines[Timer.Idle])
        }
        val lost = fired.copy(queued = true, generationLost = true)
        assertEquals<TurnOutcome?>(TurnOutcome.IdleTimedOut, TurnMachine.reduce(progress.state, lost).state.outcome)
        val superseded = Event.Frame(1, Received(Kind.Delta, 2), 12, 3)
        assertEquals(listOf<Effect>(Effect.Superseded), TurnMachine.reduce(progress.state, superseded).effects)
    }

    @Test
    fun cachedApprovalDoesNotRefreshIdleDeadlineSeed2499() {
        val waiting = TurnMachine.reduce(active, Event.Collect(1, Policy(idleMs = 60000), 0)).state
        val replay = Event.Frame(1, Received(Kind.Delta, 2), 59998, cachedReply = true)
        val step = TurnMachine.reduce(waiting, replay)
        assertEquals(waiting.deadlines, step.state.deadlines)
        assertEquals(0, step.effects.filterIsInstance<Effect.StartTimer>().size)
        val expired = TurnMachine.reduce(step.state, Event.TimerFired(1, Timer.Idle, 60000))
        assertEquals<TurnOutcome?>(TurnOutcome.IdleTimedOut, expired.state.outcome)
    }
}
