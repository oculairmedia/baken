package ca.oculair.baken.data.runtime

internal object TurnMachine {
    data class State(
        val token: Long = 0,
        val generation: Long = 0,
        val phase: TurnLeasePhase = TurnLeasePhase.Terminal,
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
        data class Start(override val token: Long, val generation: Long) : Event
        data class Bound(override val token: Long, val runId: String) : Event
        data class Queued(override val token: Long, val id: String) : Event
        data class Child(override val token: Long, val id: String) : Event
        data class Tool(override val token: Long, val id: String, val opened: Boolean) : Event
        data class Approval(override val token: Long, val id: String, val tool: String?) : Event
        data class Stop(override val token: Long, val runId: String?) : Event
        data class Aborted(override val token: Long, val named: Boolean, val success: Boolean, val aborted: Boolean) : Event
        data class Disconnected(override val token: Long, val now: Long) : Event
        data class Reconnected(override val token: Long, val now: Long, val grace: Long) : Event
        data class Idle(override val token: Long) : Event
        data class End(override val token: Long, val outcome: TurnOutcome) : Event
        data class Release(override val token: Long) : Event
    }

    sealed interface Effect {
        data object Acquire : Effect
        data object Busy : Effect
        data object Abort : Effect
        data object SettleAbort : Effect
        data object ClearApprovals : Effect
        data object StopCollection : Effect
        data object Release : Effect
    }

    data class Step(val state: State, val effects: List<Effect> = emptyList())

    fun reduce(state: State, event: Event): Step {
        if (event is Event.Start) return state.admit(event)
        if (event.token != state.token || state.phase == TurnLeasePhase.Terminal) return Step(state)
        if (state.outcome != null && event !is Event.Release) return Step(state)
        return state.transition(event)
    }

    private fun State.transition(event: Event): Step = when (event) {
        is Event.Start -> admit(event)
        is Event.Bound -> bind(event)
        is Event.Queued -> Step(copy(queuedInput = event.id, phase = TurnLeasePhase.Queued))
        is Event.Child -> Step(copy(children = children + event.id))
        is Event.Tool -> Step(copy(openTools = if (event.opened) openTools + event.id else openTools - event.id))
        is Event.Approval -> approval(event)
        is Event.Stop -> stop(event)
        is Event.Aborted -> aborted(event)
        is Event.Disconnected -> Step(copy(interruptedAt = interruptedAt ?: event.now))
        is Event.Reconnected -> reconnect(event)
        is Event.Idle -> idle()
        is Event.End -> finish(event.outcome)
        is Event.Release -> release()
    }
}
