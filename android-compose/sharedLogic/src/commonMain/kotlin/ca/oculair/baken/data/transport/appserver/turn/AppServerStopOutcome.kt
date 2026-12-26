package ca.oculair.baken.data.transport.appserver.turn

/** Stopped means cancellation was accepted, not that the terminal event arrived. */
internal sealed interface AppServerStopOutcome {
    /** The App Server accepted the cancellation of the named turn. */
    data object Stopped : AppServerStopOutcome
    /** The named turn had already ended; nothing was cancelled. */
    data object StaleTurn : AppServerStopOutcome
    /** The App Server answered that it cancelled nothing, without naming the turn stale. */
    data object NotStopped : AppServerStopOutcome
    /** This connection did not advertise exact-turn cancellation; nothing was sent. */
    data object Unsupported : AppServerStopOutcome

    /** The request was refused or could not be sent. */
    data class Failed(
        /** The upstream error or a local reason, if available. */
        val error: String?,
    ) : AppServerStopOutcome
    /** No matching answer arrived, so it is unknown whether the turn was cancelled. */
    data object Pending : AppServerStopOutcome
}
