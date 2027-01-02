package ca.oculair.baken.data.turn.effect

internal data class TurnScope(val agentId: String, val conversationId: String, val actingUserId: String? = null)

internal enum class Kind { Delta, ExternalTool }
internal enum class Timer { Idle }
internal data class Received(
    val kind: Kind,
    val generation: Long,
    val scope: TurnScope? = null,
    val runId: String? = null,
    val toolId: String? = null,
    val childId: String? = null,
    val syncReply: Boolean = false,
)
internal sealed interface Effect {
    data object Superseded : Effect
    data object Retired : Effect
    data object Acquire : Effect
    data object Busy : Effect
    data class Emit(val frame: Received) : Effect
    data class Skip(val reason: String) : Effect
    data class RunExternalTool(val id: String) : Effect
    data class StartTimer(val kind: Timer, val at: Long) : Effect
    data class CancelTimer(val kind: Timer) : Effect
    data object SettleAbort : Effect
    data object ClearApprovals : Effect
    data object StopCollection : Effect
    data object Release : Effect
}

