package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.manifest.PartyIdentity
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.port.BackendCall
import com.letta.mobile.data.voice.backend.port.BackendConnection
import com.letta.mobile.data.voice.backend.port.BackendFailure
import com.letta.mobile.data.voice.backend.port.BackendName
import com.letta.mobile.data.voice.backend.port.HostExtensions
import com.letta.mobile.data.voice.backend.port.PreambleRejected
import com.letta.mobile.data.voice.backend.port.SessionOpen
import com.letta.mobile.data.voice.backend.port.VoiceBackendPlugin
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.cancel
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Presents the existing Realtime-shaped voice adapter (`/opt/voice-live/server.py`, `ws://127.0.0.1:8999/v1/realtime`) through
 * the [VoiceBackendPlugin] port, so the host relay speaks only contract v1 while the adapter stays unchanged. It is the
 * legacy shim: stage 3 replaces it with the real PersonaPlex plugin and deletes it.
 *
 * What it adds on the way: the manifest the adapter never published ([LegacyManifest]), `t_ms` stamps on the call's clock (the
 * instant the host reads each adapter frame, so a stage is "when the host could first know"), reply and sample counts the
 * adapter keeps to itself, and the `baken.live_context.v1` handshake only this adapter reads ([SessionOpen.legacyPreamble]).
 * It owns one WebSocket per [open]; [client] belongs to whoever built it.
 */
internal class LegacyRealtimeBackend(
    override val name: BackendName,
    private val url: String,
    private val client: HttpClient,
    private val clock: TimeSource = TimeSource.Monotonic,
) : VoiceBackendPlugin {
    override suspend fun connect(): BackendConnection = LegacyConnection(url, client, clock)
}

private class LegacyConnection(
    private val url: String,
    private val client: HttpClient,
    private val clock: TimeSource,
) : BackendConnection {
    override val identity = PartyIdentity("legacy-realtime", "1")
    override val manifest: PluginManifest = LegacyManifest.manifest

    override suspend fun open(request: SessionOpen): BackendCall {
        val extensions = HostExtensions.negotiate(manifest, request)
        val clockStart = clock.markNow()
        val session = connectSocket(request)
        var started = false
        try {
            request.legacyPreamble?.let { if (!it.enqueue(session.outgoing)) throw PreambleRejected() }
            request.opening?.let { session.send(Frame.Text(ContractToLegacy.seed(it))) }
            started = true
        } finally {
            if (!started) session.cancel()
        }
        val negotiation = LegacyNegotiation(extensions)
        return LegacyCall(session, extensions, LegacyToContract(negotiation) { clockStart.elapsedNow().inWholeMilliseconds })
    }

    private suspend fun connectSocket(request: SessionOpen): DefaultClientWebSocketSession = try {
        client.webSocketSession(url) { request.legacyPreamble?.let { header(CONTEXT_HEADER, it.header) } }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw BackendFailure(BackendErrorCode.BACKEND_UNAVAILABLE)
    }

    override fun close() = Unit

    private companion object {
        const val CONTEXT_HEADER = "X-Baken-Live-Context"
    }
}

private class LegacyCall(
    private val session: DefaultClientWebSocketSession,
    override val extensions: Set<String>,
    private val toContract: LegacyToContract,
) : BackendCall {
    private val writes = Mutex()

    @Volatile private var ready = false

    @Volatile private var ended = false

    override val events: Flow<BackendEvent> = flow { readUntilEnded() }

    /** Emits the translated frames until `voice.ended`; a socket that drops first ends with `ended: error`. */
    private suspend fun FlowCollector<BackendEvent>.readUntilEnded() {
        for (frame in session.incoming) {
            if (frame is Frame.Text && !relay(frame.readText())) return
        }
        toContract.finish().forEach { emit(it) }
        // The socket dropped without voice.ended: the contract has the host say so.
        emit(BackendEvent(type = BackendEventType.ENDED, tMs = toContract.now(), reason = BackendEndReason.ERROR))
    }

    /** Emits what [text] stands for; false once the call has ended. */
    private suspend fun FlowCollector<BackendEvent>.relay(text: String): Boolean {
        for (event in toContract.translate(text)) {
            if (event.type == BackendEventType.SESSION_READY) ready = true
            emit(event)
            if (event.type == BackendEventType.ENDED) {
                ended = true
                return false
            }
        }
        return true
    }

    override suspend fun send(event: BackendEvent) {
        if (ended || !HostExtensions.allows(extensions, event)) return
        if (event.type == BackendEventType.AUDIO_IN && !ready) return
        val frame = ContractToLegacy.frame(event) ?: return
        writes.withLock { session.send(Frame.Text(frame)) }
    }

    override suspend fun end(reason: BackendEndReason) {
        send(BackendEvent(type = BackendEventType.END, reason = reason))
    }

    override fun close() {
        session.cancel()
    }
}
