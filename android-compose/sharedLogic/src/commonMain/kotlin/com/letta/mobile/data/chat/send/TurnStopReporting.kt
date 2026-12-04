package com.letta.mobile.data.chat.send

import com.letta.mobile.data.transport.api.TurnStopOutcome
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.telemetryAttributes

/**
 * Whether this Stop stopped the run, logging a [TurnStopOutcome.NotStopped] as the WARN event
 * `interrupt.abortNotConfirmed` under [tag] with [attributes], its reason and its error.
 */
fun TurnStopOutcome.stoppedOrReport(tag: String, attributes: List<Pair<String, String?>>): Boolean {
    if (this is TurnStopOutcome.NotStopped) {
        Telemetry.event(
            tag, "interrupt.abortNotConfirmed",
            attrs = (attributes + listOf("reason" to reason, "error" to error)).telemetryAttributes(),
            level = Telemetry.Level.WARN,
        )
    }
    return stopped
}
