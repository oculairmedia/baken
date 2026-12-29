package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.holderTurnAnswer
import ca.oculair.baken.data.runtime.admitsParentStreamDelta
import ca.oculair.baken.data.runtime.messageText
import ca.oculair.baken.data.runtime.stringField
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerStopReason
import ca.oculair.baken.data.transport.appserver.AppServerTurnBoundary
import kotlinx.serialization.json.JsonObject

internal suspend fun collectJoinedTurn(
    request: HolderTurnFrame.Request,
    inbox: JoinedTurnInbox,
    accepted: suspend () -> Unit,
    redact: (String) -> String,
    recording: JoinedRecordTurn,
): List<HolderTurnFrame> {
    var acknowledged = false
    val answer = JoinedTurnAnswer(request)
    while (true) {
        recording.flushDue()
        val wait = recording.waitMs()
        val next = if (wait == null) inbox.next() else inbox.nextBefore(wait)
        if (next == null) continue
        val received = next.getOrNull() ?: return request.failed("child connection lost")
        val frame = received.frame
        if (frame is AppServerInboundFrame.InputAccepted && frame.requestId == request.id.value) {
            if (!frame.accepted) return request.failed("child refused input")
            if (!acknowledged) {
                recording.accepted()
                accepted()
            }
            acknowledged = true
        } else {
            recording.observe(received)
            answer.observe(frame)
        }
        if (acknowledged) answer.result(redact)?.let { return it }
    }
}


private class JoinedTurnAnswer(private val request: HolderTurnFrame.Request) {
    private val text = StringBuilder()
    private var boundary = AppServerTurnBoundary.Continuing
    private var oversized = false

    fun observe(frame: AppServerInboundFrame) {
        if (boundary != AppServerTurnBoundary.Continuing) return
        when (frame) {
            is AppServerInboundFrame.StreamDelta -> observeDelta(frame)
            is AppServerInboundFrame.TurnFinished -> if (frame.matches(request)) {
                boundary = AppServerStopReason.boundaryOf(frame.stopReason)
            }
            is AppServerInboundFrame.ControlRequest -> if (frame.request.stringField("subtype") == "can_use_tool") {
                boundary = AppServerTurnBoundary.AwaitingApproval
            }
            else -> Unit
        }
    }

    private fun observeDelta(frame: AppServerInboundFrame.StreamDelta) {
        val delta = frame.delta as? JsonObject ?: return
        if (frame.subagentId != null || !admitsParentStreamDelta(delta, frame.runtime)) return
        when (delta.stringField("message_type")) {
            "assistant_message" -> delta.messageText()?.let(::append)
            "stop_reason" -> boundary = AppServerStopReason.boundaryOf(delta.stringField("stop_reason") ?: delta.stringField("reason"))
            "approval_request_message" -> boundary = AppServerTurnBoundary.AwaitingApproval
        }
    }

    private fun append(chunk: String) {
        if (chunk.length > MAX_ANSWER_CHARS - text.length) oversized = true
        if (!oversized) text.append(chunk)
    }

    fun result(redact: (String) -> String): List<HolderTurnFrame>? = when (boundary) {
        AppServerTurnBoundary.Continuing -> null
        AppServerTurnBoundary.AwaitingApproval -> request.failed("approval needed")
        AppServerTurnBoundary.Cancelled, AppServerTurnBoundary.Failed -> request.failed("child turn failed")
        AppServerTurnBoundary.Completed -> if (oversized) request.failed("answer too large")
            else holderTurnAnswer(request.id, redact(text.toString()))
    }

    private companion object {
        const val MAX_ANSWER_CHARS = 262_144
    }
}

private fun AppServerInboundFrame.TurnFinished.matches(request: HolderTurnFrame.Request): Boolean =
    clientMessageIds.isEmpty() || request.messageIdentity.value in clientMessageIds
