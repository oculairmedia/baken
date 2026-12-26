package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.transport.api.TurnStopOutcome
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.telemetryAttributes

/**
 * Whether this Stop stopped the run, logging a [TurnStopOutcome.NotStopped] as the WARN event
 * `interrupt.abortNotConfirmed` under [tag] with [attributes], its reason and its error.
 */
private fun TurnStopOutcome.stoppedOrReport(tag: String, attributes: List<Pair<String, String?>>): Boolean {
    if (this is TurnStopOutcome.NotStopped) {
        Telemetry.event(
            tag, "interrupt.abortNotConfirmed",
            attrs = (attributes + listOf("reason" to reason, "error" to error)).telemetryAttributes(),
            level = Telemetry.Level.WARN,
        )
    }
    return stopped
}
