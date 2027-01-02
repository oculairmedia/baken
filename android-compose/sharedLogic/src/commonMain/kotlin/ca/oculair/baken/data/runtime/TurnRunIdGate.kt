package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerStopReason
import ca.oculair.baken.data.transport.appserver.AppServerTurnBoundary
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Tracks mid-turn run-id promotion so late frames from a superseded run cannot
 * mutate the active lease. Extracted from [AppServerTurnEngine] to
 * keep that hotspot's cohesion from degrading further under fanout wiring.
 */
internal class TurnRunIdGate(private val slot: TurnLeaseSlot) {
    fun accepts(received: AppServerReceivedFrame, leaseToken: Long): Boolean {
        val state = slot.state
        return state.token == leaseToken && received.frameRunIdOrNull() !in state.superseded
    }

    fun promote(runId: String, leaseToken: Long) {
        slot.apply(ca.oculair.baken.data.turn.TurnMachine.Event.Promoted(leaseToken, runId))
    }
}

internal fun AppServerReceivedFrame.frameRunIdOrNull(): String? {
    val streamDelta = frame as? AppServerInboundFrame.StreamDelta ?: return null
    return runCatching {
        streamDelta.delta.jsonObject["run_id"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()?.takeIf { it.isNotBlank() }
}

internal fun AppServerReceivedFrame.terminalMessageTypeOrNull(): String? {
    val streamDelta = frame as? AppServerInboundFrame.StreamDelta ?: return null
    return runCatching {
        streamDelta.delta.jsonObject["message_type"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
}

internal fun AppServerReceivedFrame.stopReasonOrNull(): String? {
    val streamDelta = frame as? AppServerInboundFrame.StreamDelta ?: return null
    return runCatching {
        val delta = streamDelta.delta.jsonObject
        delta["stop_reason"]?.jsonPrimitive?.contentOrNull
            ?: delta["reason"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
}

internal fun AppServerReceivedFrame.carriesLifecycleTerminal(): Boolean {
    val messageType = terminalMessageTypeOrNull() ?: return false
    return messageType == "stop_reason" ||
        messageType == "error_message" ||
        messageType == "loop_error"
}

/** An explicit `is_terminal: false` error is a recoverable notice. */
internal fun AppServerReceivedFrame.isNonTerminalErrorDelta(): Boolean {
    val streamDelta = frame as? AppServerInboundFrame.StreamDelta ?: return false
    return runCatching {
        streamDelta.delta.jsonObject["is_terminal"]?.jsonPrimitive?.contentOrNull == "false"
    }.getOrDefault(false)
}

internal fun AppServerReceivedFrame.lifecycleStatusFromTerminal(): ca.oculair.baken.runtime.RuntimeRunStatus? {
    if (!carriesLifecycleTerminal()) return null
    return when (terminalMessageTypeOrNull()) {
        "error_message", "loop_error" ->
            ca.oculair.baken.runtime.RuntimeRunStatus.Failed.takeUnless { isNonTerminalErrorDelta() }
        // Same reading as the mapper: `requires_approval` pauses the run, it never settles it.
        "stop_reason" -> when (AppServerStopReason.boundaryOf(stopReasonOrNull())) {
            AppServerTurnBoundary.AwaitingApproval, AppServerTurnBoundary.Continuing -> null
            AppServerTurnBoundary.Cancelled -> ca.oculair.baken.runtime.RuntimeRunStatus.Cancelled
            AppServerTurnBoundary.Failed -> ca.oculair.baken.runtime.RuntimeRunStatus.Failed
            AppServerTurnBoundary.Completed -> ca.oculair.baken.runtime.RuntimeRunStatus.Completed
        }
        else -> null
    }
}
