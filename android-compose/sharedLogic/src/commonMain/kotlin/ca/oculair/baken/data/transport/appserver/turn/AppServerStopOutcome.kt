package ca.oculair.baken.data.transport.appserver.turn

/** Stopped means cancellation was accepted, not that the terminal event arrived. */
sealed interface AppServerStopOutcome {
    data object Stopped : AppServerStopOutcome
    data object StaleTurn : AppServerStopOutcome
    data object NotStopped : AppServerStopOutcome
    data class Failed(val error: String?) : AppServerStopOutcome
    data object Pending : AppServerStopOutcome
}
