package com.letta.mobile.data.runtime.delivery

/** The outcome of offering text to a turn that is already being collected. */
internal sealed interface ActiveTurnInputSubmission {
    /** The server accepted the input; this does not claim that the held turn consumed it yet. */
    data class Accepted(val disposition: InputAcceptance) : ActiveTurnInputSubmission

    /** The server did not acknowledge delivery, so acceptance and consumption are both unknown. */
    data class Unacknowledged(val reason: String) : ActiveTurnInputSubmission

    /** The input was not sent because this engine no longer owns the requested active turn. */
    data class NotActive(val reason: String) : ActiveTurnInputSubmission

    /** The server refused the input, or delivery could not be confirmed. */
    data class Rejected(val failure: InputAcceptance.Failure) : ActiveTurnInputSubmission
}

/** Immutable ownership captured before deferred input reaches the engine. */
internal data class ActiveTurnInputTarget(
    val agentId: String,
    val conversationId: String,
    val leaseToken: Long,
    val connectionGeneration: Long,
    val actingUserId: String?,
)

internal fun InputAcceptance.toActiveTurnSubmission(): ActiveTurnInputSubmission = when (this) {
    InputAcceptance.Started,
    InputAcceptance.Queued,
    -> ActiveTurnInputSubmission.Accepted(this)
    is InputAcceptance.Unacknowledged -> ActiveTurnInputSubmission.Unacknowledged(reason)
    is InputAcceptance.Failure -> error("input failure must be handled before projection")
}
