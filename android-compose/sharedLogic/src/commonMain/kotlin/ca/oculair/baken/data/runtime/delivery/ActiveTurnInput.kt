package ca.oculair.baken.data.runtime.delivery

/** The outcome of offering text to a turn that is already being collected. */
internal sealed interface ActiveTurnInputSubmission {
    /** The server accepted the input; this does not claim that the held turn consumed it yet. */
    data class Accepted(val disposition: InputAcceptance) : ActiveTurnInputSubmission

    /** The server did not acknowledge delivery, so acceptance and consumption are both unknown. */
    data class Unacknowledged(val reason: String) : ActiveTurnInputSubmission

    /** The input was not sent because this engine no longer owns the requested active turn. */
    data class NotActive(val reason: String) : ActiveTurnInputSubmission

    /** The server explicitly refused the input. */
    data class Rejected(val failure: InputAcceptance.Failure) : ActiveTurnInputSubmission
}

/** Immutable ownership captured before deferred input reaches the engine. */
internal data class ActiveTurnInputTarget(
    val agentId: String,
    val conversationId: String,
    val leaseToken: Long,
    val connectionGeneration: Long,
    val actingUserId: String?,
    /** Original client message id that acquired the lease, retained through server run promotion. */
    val ownerMessage: String,
) {
    /** Whether [target] names another agent or conversation. */
    fun hasDifferentScope(target: ActiveTurnInputTarget): Boolean =
        agentId != target.agentId || conversationId != target.conversationId
}

internal fun InputAcceptance.toActiveTurnSubmission(): ActiveTurnInputSubmission = when (this) {
    InputAcceptance.Started,
    InputAcceptance.Queued,
    -> ActiveTurnInputSubmission.Accepted(this)
    is InputAcceptance.Unacknowledged -> ActiveTurnInputSubmission.Unacknowledged(reason)
    is InputAcceptance.Failure -> error("input failure must be handled before projection")
}
