package ca.oculair.baken.data.transport.iroh.steering

/** Keep unknown delivery separate from a refusal that permits safe queueing. */
internal sealed interface IrohTurnSteeringOutcome {
    data object Accepted : IrohTurnSteeringOutcome
    data class Unacknowledged(val reason: String) : IrohTurnSteeringOutcome
    data class Rejected(val reason: String) : IrohTurnSteeringOutcome
    data class NotActive(val reason: String) : IrohTurnSteeringOutcome
    data class ReadyFailed(val reason: String) : IrohTurnSteeringOutcome
    data object EngineUnavailable : IrohTurnSteeringOutcome
    data object WrongAgent : IrohTurnSteeringOutcome
    data object UnsupportedAttachment : IrohTurnSteeringOutcome
    data object Cancelling : IrohTurnSteeringOutcome
}
