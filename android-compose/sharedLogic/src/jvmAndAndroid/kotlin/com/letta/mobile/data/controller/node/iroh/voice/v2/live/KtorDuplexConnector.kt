package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.parameter
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * [DuplexConnector] to the PersonaPlex/Moshi duplex server's call socket (`GET {base}/api/chat?voice_prompt=&text_prompt=`,
 * a WebSocket). [baseUrl] is the server's `ws://` or `wss://` origin (the host's own loopback by default: the duplex
 * server has no authentication and is never exposed to a client). An isolated Ktor client with no logging.
 */
internal class KtorDuplexConnector(
    engine: HttpClientEngine,
    private val baseUrl: String = DEFAULT_BASE_URL,
) : DuplexConnector {
    private val client = HttpClient(engine) {
        install(WebSockets)
        install(HttpTimeout) { connectTimeoutMillis = CONNECT_TIMEOUT_MS }
    }

    override suspend fun open(persona: DuplexPersona): DuplexLink {
        val session = try {
            client.webSocketSession("${baseUrl.trimEnd('/')}$CALL_PATH") {
                parameter("voice_prompt", persona.voicePrompt)
                parameter("text_prompt", persona.textPrompt)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            throw VoiceV2Refusal(VoiceV2Failure.UPSTREAM_UNREACHABLE)
        }
        return object : DuplexLink {
            override val incoming: Flow<DuplexFrame> = flow {
                for (frame in session.incoming) {
                    if (frame is Frame.Binary) emit(DuplexWire.decode(frame.readBytes()))
                }
            }

            override suspend fun send(frame: DuplexFrame) {
                DuplexWire.encode(frame)?.let { session.send(Frame.Binary(true, it)) }
            }

            override suspend fun close() {
                runCatching { session.close() }
            }
        }
    }

    /** Releases the HTTP client. */
    fun close() {
        client.close()
    }

    internal companion object {
        /** The duplex server as the host reaches it. */
        const val DEFAULT_BASE_URL: String = "ws://127.0.0.1:8998"
        private const val CALL_PATH = "/api/chat"
        private const val CONNECT_TIMEOUT_MS = 3_000L
    }
}
