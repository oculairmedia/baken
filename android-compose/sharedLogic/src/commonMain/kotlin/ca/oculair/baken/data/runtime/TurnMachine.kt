package ca.oculair.baken.data.runtime

internal object TurnMachine {
    enum class Kind { Delta, StopReason, TurnFinished, ToolCall, ToolReturn, ApprovalRequest, ApprovalResponse, ExternalTool, Error }
    enum class Timer { Quiet, Idle, Reconnect }
    data class Received(
        val kind: Kind,
        val generation: Long,
        val scope: TurnRuntimeKey? = null,
        val runId: String? = null,
        val toolId: String? = null,
        val requestId: String? = null,
        val childId: String? = null,
        val stopReason: String? = null,
        val sequence: Long? = null,
        val errorClass: String? = null,
        val syncReply: Boolean = false,
        val streamDelta: Boolean = false,
    )
    data class Policy(
        val scope: TurnRuntimeKey? = null,
        val autoApprove: Boolean = false,
        val quietMs: Long = 0,
        val idleMs: Long = 0,
        val reconnectMs: Long = 0,
    )
    data class State(
        val token: Long = 0,
        val generation: Long = 0,
        val phase: TurnLeasePhase = TurnLeasePhase.Terminal,
        val policy: Policy = Policy(),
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
        data class Frame(override val token: Long, val received: Received, val now: Long) : Event
        data class TimerFired(override val token: Long, val kind: Timer, val now: Long) : Event
        data class Queued(override val token: Long, val id: String) : Event
        data class Stop(override val token: Long, val runId: String?) : Event
        data class Aborted(override val token: Long, val named: Boolean, val success: Boolean, val aborted: Boolean) : Event
        data class Disconnected(override val token: Long, val now: Long) : Event
        data class Reconnected(override val token: Long, val now: Long) : Event
        data class StreamClosed(override val token: Long) : Event
        data class Release(override val token: Long) : Event
    }

    sealed interface Effect {
        data object Acquire : Effect
        data object Busy : Effect
        data class Emit(val frame: Received) : Effect
        data class Skip(val reason: String) : Effect
        data class AnswerApproval(val id: String, val allow: Boolean) : Effect
        data class RunExternalTool(val id: String) : Effect
        data class SubmitInput(val id: String) : Effect
        data class SendAbort(val runId: String?) : Effect
        data class StartTimer(val kind: Timer, val at: Long) : Effect
        data class CancelTimer(val kind: Timer) : Effect
        data class RecordTerminal(val status: String, val source: String) : Effect
        data class SettleTool(val id: String, val reason: String) : Effect
        data object SettleAbort : Effect
        data object ClearApprovals : Effect
        data object StopCollection : Effect
        data object Release : Effect
    }

    data class Step(val state: State, val effects: List<Effect> = emptyList())

    fun reduce(state: State, event: Event): Step {
        if (event is Event.Start) return state.admit(event)
        if (event.token != state.token || state.phase == TurnLeasePhase.Terminal) return Step(state)
        // Cleanup still needs queue identities and in-flight abort replies. Never reopen a settled tool.
        if (state.outcome != null && event !is Event.Release && event !is Event.Aborted && event !is Event.Queued) {
            return if (event is Event.Frame) state.skip("late_frame") else Step(state)
        }
        return state.transition(event)
    }

    private fun State.transition(event: Event): Step = when (event) {
        is Event.Start -> admit(event)
        is Event.Frame -> receive(event.received, event.now)
        is Event.TimerFired -> timer(event)
        is Event.Queued -> Step(copy(queuedInput = event.id, phase = if (outcome == null) TurnLeasePhase.Queued else phase))
        is Event.Stop -> stop(event)
        is Event.Aborted -> aborted(event)
        is Event.Disconnected -> disconnect(event.now)
        is Event.Reconnected -> reconnect(event)
        is Event.StreamClosed -> finish(TurnOutcome.StreamEnded)
        is Event.Release -> release()
    }
}
