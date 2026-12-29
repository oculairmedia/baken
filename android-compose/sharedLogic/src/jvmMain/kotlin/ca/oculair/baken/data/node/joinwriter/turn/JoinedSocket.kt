package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

internal class JoinedSocket(
    private val connected: (JoinedSocket, WebSocket) -> Unit,
    private val receive: (JoinedSocket, AppServerReceivedFrame) -> Unit,
    private val lost: (JoinedSocket) -> Unit,
    private val sendReady: (JoinedSocket) -> Unit,
    private val demandOnReceive: Boolean = true,
) : WebSocket.Listener, AutoCloseable {
    var socket: WebSocket? = null
    var handshake: CompletableFuture<WebSocket>? = null
    private var sending: CompletableFuture<WebSocket>? = null
    private val message = StringBuilder()

    val canSend get() = sending?.isDone != false

    fun send(command: String) {
        runCatching {
            val delivery = checkNotNull(socket).sendText(command, true)
            sending = delivery
            if (delivery.isDone) delivery.join() else delivery.whenCompleteAsync { _, error ->
                if (error != null) lost(this) else sendReady(this)
            }
        }.onFailure { lost(this) }
    }

    override fun onOpen(webSocket: WebSocket) = connected(this, webSocket)

    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
        if (data.length > MAX_FRAME_CHARS - message.length) return onClose(webSocket, 0, "oversized frame")
        message.append(data)
        if (last) {
            val frame = runCatching { AppServerProtocol.decodeFrame(message.toString()) }.getOrNull()
            message.clear()
            if (frame == null || frame.frame is AppServerInboundFrame.DecodeFailure) {
                return onClose(webSocket, 0, "undecodable frame")
            }
            receive(this, frame)
        }
        if (!last || demandOnReceive) webSocket.request(1)
        return null
    }

    override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? =
        onClose(webSocket, 0, "unexpected binary frame")

    override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
        lost(this)
        return null
    }

    override fun onError(webSocket: WebSocket, error: Throwable) = lost(this)

    override fun close() {
        handshake?.cancel(true)
        socket?.abort()
    }
}

private const val MAX_FRAME_CHARS = 4 * 1024 * 1024
