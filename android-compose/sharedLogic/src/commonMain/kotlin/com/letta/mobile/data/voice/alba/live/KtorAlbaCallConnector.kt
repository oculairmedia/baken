package com.letta.mobile.data.voice.alba.live

import com.letta.mobile.data.voice.alba.wire.AlbaSidecarUrl
import com.letta.mobile.data.voice.alba.wire.AlbaWire
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.parameter
import io.ktor.client.request.url
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.takeFrom
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Opens the call's WebSocket with Ktor on the supplied [engine]. The frame size is deliberately
 * left at Ktor's default: the OkHttp engine refuses to connect when `maxFrameSize` is set, and the
 * call's frames are small. No request timeout applies to the socket's life; only connecting is bounded.
 */
class KtorAlbaCallConnector(
    engine: HttpClientEngine,
    private val baseUrl: AlbaSidecarUrl,
    connectTimeout: Duration = 10.seconds,
) : AlbaCallConnector {
    private val client = HttpClient(engine) {
        install(WebSockets)
        install(HttpTimeout) { connectTimeoutMillis = connectTimeout.inWholeMilliseconds }
    }

    override suspend fun connect(query: List<Pair<String, String>>): AlbaCallSocket {
        val target = socketUrl()
        val session = client.webSocketSession {
            url(target.toString())
            query.forEach { (name, value) -> parameter(name, value) }
        }
        return KtorAlbaCallSocket(session)
    }

    /** Cancels the sockets in flight and closes the client. */
    fun close() {
        client.coroutineContext.cancel()
        client.close()
    }

    private fun socketUrl(): Url {
        val base = Url(baseUrl.value)
        val secure = base.protocol == URLProtocol.HTTPS || base.protocol == URLProtocol.WSS
        return URLBuilder().takeFrom(base).apply {
            protocol = if (secure) URLProtocol.WSS else URLProtocol.WS
            pathSegments = base.segments.filter { it.isNotEmpty() } + AlbaWire.CHAT_PATH.trim('/').split('/')
        }.build()
    }
}

private class KtorAlbaCallSocket(private val session: DefaultClientWebSocketSession) : AlbaCallSocket {
    override val events: Flow<SocketEvent> = flow {
        try {
            for (frame in session.incoming) {
                if (frame is Frame.Binary) emit(SocketEvent.Message(frame.readBytes()))
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            emit(SocketEvent.Closed(null, "connection lost"))
            return@flow
        }
        val reason = withTimeoutOrNull(CLOSE_REASON_WAIT) { session.closeReason.await() }
        emit(SocketEvent.Closed(reason?.code?.toInt(), reason?.message.orEmpty()))
    }

    override suspend fun send(message: ByteArray) = session.send(Frame.Binary(true, message))

    override suspend fun close(code: Int, reason: String) {
        runCatching { session.close(CloseReason(code.toShort(), reason)) }
    }

    private companion object {
        val CLOSE_REASON_WAIT = 1.seconds
    }
}
