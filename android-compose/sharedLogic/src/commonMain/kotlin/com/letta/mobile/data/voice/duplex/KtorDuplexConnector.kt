package com.letta.mobile.data.voice.duplex

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Duplex sockets over Ktor WebSockets on a fresh client per call, on an engine from [engine]; the
 * client and the engine are closed with the socket. No authentication: the Alba server is reached
 * only on the person's private network.
 */
class KtorDuplexConnector(private val engine: () -> HttpClientEngine) : DuplexConnector {
    override suspend fun connect(url: String): DuplexSocket {
        val client = HttpClient(engine()) { install(WebSockets) }
        val session = try {
            client.webSocketSession(url)
        } catch (cancelled: CancellationException) {
            client.close()
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            client.close()
            throw failure
        }
        return object : DuplexSocket {
            override val incoming: Flow<ByteArray> =
                session.incoming.consumeAsFlow().filterIsInstance<Frame.Binary>().map { it.readBytes() }

            override suspend fun send(message: ByteArray) = session.send(Frame.Binary(true, message))

            override suspend fun close() = withContext(NonCancellable) {
                runCatching { session.close() }
                client.close()
            }
        }
    }
}
