package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull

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
        val inbox = JoinedTurnInbox(input.runtime)
        val socket = inbox.socket
        return try {
            val ws = connect(socket).also { socket.handshake = it }.await()
            ws.sendText(AppServerProtocol.encodeCommand(input), true).await()
            val result = withTimeoutOrNull(timeoutMs) { collectJoinedTurn(request, inbox, accepted, redact) }
            if (result == null || result == request.failed("approval needed")) {
                if (!abortJoinedTurn(ws, inbox, input.runtime)) return request.failed("child abort unconfirmed")
            }
            result ?: request.failed("child turn timed out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            request.failed("child connection lost")
        } finally {
            inbox.close()
            socket.close()
        }
    }

}

private fun HolderTurnFrame.Request.input() = AppServerCommand.Input(
    runtime = AppServerRuntimeScope(agentId = agent.value, conversationId = childConversation()),
    payload = AppServerInputPayload.CreateMessage(
        messages = listOf(AppServerInputMessage.userText(text, messageIdentity.value)),
    ),
    requestId = id.value,
)

internal val HolderTurnFrame.Request.messageIdentity get() = clientMessageId ?: id

private fun HolderTurnFrame.Request.childConversation(): String =
    if (IdFormats.isDefaultConversation(conversation.value)) IdFormats.DEFAULT_CONVERSATION_ID else conversation.value

internal fun HolderTurnFrame.Request.failed(reason: String) = listOf(HolderTurnFrame.Failed(id, reason))
