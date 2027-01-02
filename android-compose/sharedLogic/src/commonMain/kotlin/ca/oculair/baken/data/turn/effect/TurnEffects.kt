package ca.oculair.baken.data.turn.effect

internal data class TurnScope(val agentId: String, val conversationId: String, val actingUserId: String? = null)

internal enum class Kind { Delta, StopReason, TurnFinished, ToolCall, ToolReturn, ApprovalRequest, ApprovalResponse, ExternalTool, Error }
internal enum class Timer { Quiet, Idle, Reconnect }
internal data class Received(
    val kind: Kind,
    val generation: Long,
    val scope: TurnScope? = null,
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
internal sealed interface Effect {
    data object Superseded : Effect
    data object Retired : Effect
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

