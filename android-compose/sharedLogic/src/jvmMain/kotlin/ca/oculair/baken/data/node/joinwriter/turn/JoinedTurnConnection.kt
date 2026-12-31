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
    private val source: DiskHolderRecords,
    private val connect: (JoinedSocket) -> CompletableFuture<WebSocket>,
) {
    suspend fun run(
        request: HolderTurnFrame.Request,
        accepted: suspend () -> Unit,
        redact: (String) -> String,
    ): List<HolderTurnFrame> {
        val input = request.input()
        val recording = JoinedRecordTurn(source, request, redact)
        if (!recording.reserve()) return listOf(HolderTurnFrame.Refused(request.id, "holder storage; not sent"))
        val inbox = JoinedTurnInbox(input.runtime)
        val socket = inbox.socket
        return try {
            val ws = connect(socket).also { socket.handshake = it }.await()
            ws.sendText(AppServerProtocol.encodeCommand(input), true).await()
            val result = collectOrAbort(ws, inbox, input.runtime) {
                collectJoinedTurn(inbox, accepted, redact, recording)
            }
            if (request.needsAbort(result)) {
                if (!abortJoinedTurn(ws, inbox, input.runtime)) return request.failed("child abort unconfirmed")
            }
            request.completedOrTimeout(result)
        } catch (_: HolderRecordCapacity) {
            RECORD_LOG.warning("Joined holder record capacity reached")
            request.failed("holder record capacity reached")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            request.failed("child connection lost")
        } finally {
            inbox.close()
            socket.close()
            recording.close()
        }
    }

    private suspend fun collectOrAbort(
        ws: WebSocket,
        inbox: JoinedTurnInbox,
        runtime: AppServerRuntimeScope,
        collect: suspend () -> List<HolderTurnFrame>,
    ) = try {
        withTimeoutOrNull(timeoutMs) { collect() }
    } catch (full: HolderRecordCapacity) {
        abortJoinedTurn(ws, inbox, runtime)
        throw full
    }

    private companion object {
        val RECORD_LOG: java.util.logging.Logger = java.util.logging.Logger.getLogger(JoinedTurnConnection::class.java.name)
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

private fun HolderTurnFrame.Request.needsAbort(result: List<HolderTurnFrame>?) =
    result == null || result == failed("approval needed")

private fun HolderTurnFrame.Request.completedOrTimeout(result: List<HolderTurnFrame>?) =
    result ?: failed("child turn timed out")

private fun JoinedRecordTurn.reserve(): Boolean = try {
    begin()
    true
} catch (_: HolderRecordCapacity) {
    false
} catch (_: java.io.IOException) {
    false
}
