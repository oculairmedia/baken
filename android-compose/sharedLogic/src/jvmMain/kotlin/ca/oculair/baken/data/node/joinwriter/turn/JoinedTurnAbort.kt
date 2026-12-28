package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import java.net.http.WebSocket
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun abortJoinedTurn(ws: WebSocket, inbox: JoinedTurnInbox, scope: AppServerRuntimeScope): Boolean {
    val id = java.util.UUID.randomUUID().toString()
    val command = AppServerCommand.AbortMessage(scope, requestId = id)
    return withTimeoutOrNull(ABORT_TIMEOUT_MS) {
        ws.sendText(AppServerProtocol.encodeCommand(command), true).await()
        while (true) {
            val received = inbox.next().getOrNull() ?: break
            val frame = received.frame
            if (frame is AppServerInboundFrame.AbortMessageResponse && frame.requestId == id) {
                return@withTimeoutOrNull frame.success && frame.aborted
            }
        }
        false
    } ?: false
}


private const val ABORT_TIMEOUT_MS = 5_000L
