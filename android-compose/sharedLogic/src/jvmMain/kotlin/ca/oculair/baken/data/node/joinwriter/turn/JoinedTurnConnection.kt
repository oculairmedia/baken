package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.holderTurnAnswer
import ca.oculair.baken.data.runtime.admitsParentStreamDelta
import ca.oculair.baken.data.runtime.messageText
import ca.oculair.baken.data.runtime.stringField
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.AppServerStopReason
import ca.oculair.baken.data.transport.appserver.AppServerTurnBoundary
import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

internal class JoinedTurnConnection(
    private val timeoutMs: Long,
    private val connect: (JoinedSocket) -> CompletableFuture<WebSocket>,
) {
    suspend fun run(
        request: HolderTurnFrame.Request,
        accepted: suspend () -> Unit,
        redact: (String) -> String,
    ): List<HolderTurnFrame> {
        val input = request.input()
        val frames = Channel<AppServerInboundFrame>(FRAME_BACKLOG)
        val socket = JoinedSocket(
            connected = { source, ws -> source.socket = ws; ws.request(1) },
            receive = { _, received ->
                val frame = received.frame
                if (frame.runtime?.copy(actingUserId = null) == input.runtime && frames.trySend(frame).isFailure) frames.close()
            },
            lost = { frames.close() },
            sendReady = {},
        )
        return try {
            val ws = connect(socket).also { socket.handshake = it }.await()
            ws.sendText(AppServerProtocol.encodeCommand(input), true).await()
            val result = withTimeoutOrNull(timeoutMs) { collectTurn(request, frames, accepted, redact) }
            if (result == null || result == request.failed("approval needed")) {
                if (!abort(ws, frames, input.runtime)) return request.failed("child abort unconfirmed")
            }
            result ?: request.failed("child turn timed out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            request.failed("child connection lost")
        } finally {
            frames.cancel()
            socket.close()
        }
    }

    private suspend fun abort(ws: WebSocket, frames: Channel<AppServerInboundFrame>, scope: AppServerRuntimeScope): Boolean {
        val id = java.util.UUID.randomUUID().toString()
        val command = AppServerCommand.AbortMessage(scope, requestId = id)
        return withTimeoutOrNull(ABORT_TIMEOUT_MS) {
            ws.sendText(AppServerProtocol.encodeCommand(command), true).await()
            for (frame in frames) {
                if (frame is AppServerInboundFrame.AbortMessageResponse && frame.requestId == id) {
                    return@withTimeoutOrNull frame.success && frame.aborted
                }
            }
            false
        } ?: false
    }

    private suspend fun collectTurn(
        request: HolderTurnFrame.Request,
        frames: Channel<AppServerInboundFrame>,
        accepted: suspend () -> Unit,
        redact: (String) -> String,
    ): List<HolderTurnFrame> {
        var acknowledged = false
        val answer = JoinedTurnAnswer(request)
        for (frame in frames) {
            if (frame is AppServerInboundFrame.InputAccepted && frame.requestId == request.id.value) {
                if (!frame.accepted) return request.failed("child refused input")
                if (!acknowledged) accepted()
                acknowledged = true
            } else {
                answer.observe(frame)
            }
            if (acknowledged) answer.result(redact)?.let { return it }
        }
        return request.failed("child connection lost")
    }

    private companion object {
        // Holds what the child streams while the acceptance travels to the server; overflow ends the turn as lost.
        const val FRAME_BACKLOG = 8_192
        const val ABORT_TIMEOUT_MS = 5_000L
    }
}

private fun HolderTurnFrame.Request.input() = AppServerCommand.Input(
    runtime = AppServerRuntimeScope(agentId = agent.value, conversationId = childConversation()),
    payload = AppServerInputPayload.CreateMessage(
        messages = listOf(AppServerInputMessage.userText(text, id.value)),
    ),
    requestId = id.value,
)

private fun HolderTurnFrame.Request.childConversation(): String =
    if (IdFormats.isDefaultConversation(conversation.value)) IdFormats.DEFAULT_CONVERSATION_ID else conversation.value

private fun HolderTurnFrame.Request.failed(reason: String) = listOf(HolderTurnFrame.Failed(id, reason))

private class JoinedTurnAnswer(private val request: HolderTurnFrame.Request) {
    private val text = StringBuilder()
    private var boundary = AppServerTurnBoundary.Continuing
    private var oversized = false

    fun observe(frame: AppServerInboundFrame) {
        if (boundary != AppServerTurnBoundary.Continuing) return
        when (frame) {
            is AppServerInboundFrame.StreamDelta -> observeDelta(frame)
            is AppServerInboundFrame.TurnFinished -> if (frame.clientMessageIds.isEmpty() || request.id.value in frame.clientMessageIds) {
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
