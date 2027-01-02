package ca.oculair.baken.data.turn

import ca.oculair.baken.data.turn.effect.TurnScope

import ca.oculair.baken.data.turn.effect.Effect

import ca.oculair.baken.data.turn.effect.Received

import ca.oculair.baken.data.turn.effect.Timer

internal object TurnMachine {
    data class Policy(
        val scope: TurnScope? = null,
        val autoApprove: Boolean = false,
        val quietMs: Long = 0,
        val idleMs: Long = 0,
        val reconnectMs: Long = 0,
    )
    data class Owner(
        val runtimeId: String,
        val agentId: String?,
        val conversationId: String?,
        val acquiredAtMs: Long,
        val processRole: String?,
        val settleDeadlineMs: Long?,
        val watchdogDeadlineMs: Long?,
        val lastTerminal: String? = null,
        val lastTerminalSource: String? = null,
        val lastTerminalAtMs: Long? = null,
        val lastTerminalSeq: Long? = null,
        val lastTerminalScopeMatched: Boolean? = null,
    )
    data class State(
        val token: Long = 0,
        val generation: Long = 0,
        val phase: TurnLeasePhase = TurnLeasePhase.Terminal,
        val policy: Policy = Policy(),
        val usedTokens: Set<Long> = emptySet(),
        val owner: Owner? = null,
        val cachedScope: TurnScope? = null,
        val superseded: Set<String> = emptySet(),
        val releaseReason: String? = null,
        val pendingTerminal: Received? = null,
        val deadlines: Map<Timer, Long> = emptyMap(),
        val runId: String? = null,
        val children: Set<String> = emptySet(),
        val openTools: Set<String> = emptySet(),
        val approvals: Map<String, String> = emptyMap(),
        val queuedInput: String? = null,
        val interruptedAt: Long? = null,
        val abortRequested: Boolean = false,
        val outcome: TurnOutcome? = null,
    )

    sealed interface Event {
        val token: Long
        data class Start(override val token: Long, val generation: Long, val policy: Policy = Policy(), val now: Long = 0) : Event
        sealed interface LeaseEvent : Event
        data class AcquireLease(override val token: Long, val generation: Long, val owner: Owner) : LeaseEvent
        data class ScopeChanged(override val token: Long, val scope: TurnScope?) : LeaseEvent
        data class PhaseChanged(override val token: Long, val phase: TurnLeasePhase) : LeaseEvent
        data class Carried(override val token: Long, val generation: Long) : LeaseEvent
        data class Promoted(override val token: Long, val run: String) : LeaseEvent
        data class Retire(override val token: Long, val expected: TurnLeasePhase) : LeaseEvent
        data class TerminalNoted(
            override val token: Long,
            val status: String?,
            val source: String?,
            val at: Long,
            val seq: Long?,
            val scopeMatched: Boolean?,
        ) : LeaseEvent
        data class Collect(override val token: Long, val policy: Policy, val now: Long) : LeaseEvent
        data class Completed(override val token: Long, val result: TurnOutcome) : LeaseEvent
        data class Exit(override val token: Long, val reason: String) : LeaseEvent
        data class Frame(
            override val token: Long,
            val received: Received,
            val now: Long,
            val liveGeneration: Long? = null,
            val cachedReply: Boolean = false,
        ) : Event
        data class TimerFired(
            override val token: Long,
            val kind: Timer,
            val now: Long,
            val approvals: Boolean = false,
            val queued: Boolean = false,
            val generationLost: Boolean = false,
        ) : Event
        data class Queued(override val token: Long, val id: String) : Event
        data class Stop(override val token: Long, val runId: String?) : Event
        data class Aborted(override val token: Long, val named: Boolean, val success: Boolean, val aborted: Boolean) : Event
        data class Disconnected(override val token: Long, val now: Long) : Event
        data class Reconnected(override val token: Long, val now: Long) : Event
        data class StreamClosed(override val token: Long) : Event
        data class Release(override val token: Long) : Event
    }

    data class Step(val state: State, val effects: List<Effect> = emptyList())

    fun reduce(state: State, event: Event): Step {
        when (event) {
            is Event.AcquireLease -> return state.acquire(event)
            is Event.ScopeChanged -> return state.cache(event)
            is Event.Start -> return state.admit(event)
            else -> return state.reduceHeld(event)
        }
    }

    private fun State.reduceHeld(event: Event): Step {
        if (!accepts(event)) return Step(this)
        // Cleanup still needs queue identities and in-flight abort replies. Never reopen a settled tool.
        if (outcome != null && event.closesOrProjects()) {
            return if (event is Event.Frame) skip("late_frame") else Step(this)
        }
        return transition(event)
    }

    private fun State.cache(event: Event.ScopeChanged) =
        if (event.token == token) Step(copy(cachedScope = event.scope)) else Step(this)

    private fun State.accepts(event: Event) = event.token == token && phase != TurnLeasePhase.Terminal

    private fun Event.closesOrProjects() =
        this is Event.Frame || this is Event.TimerFired || this is Event.Completed || this is Event.StreamClosed

    private fun State.transition(event: Event): Step = when (event) {
        is Event.Start -> admit(event)
        is Event.LeaseEvent -> leaseStep(event)
        is Event.Frame -> receiveEvent(event)
        is Event.TimerFired -> timer(event)
        is Event.Queued -> Step(copy(queuedInput = event.id, phase = if (outcome == null) TurnLeasePhase.Queued else phase))
        is Event.Stop -> stop(event)
        is Event.Aborted -> aborted(event)
        is Event.Disconnected -> disconnect(event.now)
        is Event.Reconnected -> reconnect(event)
        is Event.StreamClosed -> finish(TurnOutcome.StreamEnded)
        is Event.Release -> release()
    }
    private fun State.leaseStep(event: Event.LeaseEvent): Step = when (event) {
        is Event.AcquireLease -> acquire(event)
        is Event.ScopeChanged -> Step(copy(cachedScope = event.scope))
        is Event.PhaseChanged -> changePhase(event.phase)
        is Event.Carried -> Step(copy(generation = maxOf(generation, event.generation)))
        is Event.Promoted -> promote(event.run)
        is Event.TerminalNoted -> note(event)
        is Event.Retire -> retire(event)
        is Event.Collect -> Step(copy(policy = event.policy)).watch(event.now)
        is Event.Completed -> finish(event.result)
        is Event.Exit -> Step(copy(releaseReason = releaseReason ?: event.reason))
    }
}
