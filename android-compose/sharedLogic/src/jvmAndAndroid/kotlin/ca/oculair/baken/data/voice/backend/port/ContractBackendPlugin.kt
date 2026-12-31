package ca.oculair.baken.data.voice.backend.port

import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.data.voice.backend.manifest.AudioTransport
import ca.oculair.baken.data.voice.backend.manifest.BargeInMode
import ca.oculair.baken.data.voice.backend.manifest.ManifestMode
import ca.oculair.baken.data.voice.backend.manifest.PartyIdentity
import ca.oculair.baken.data.voice.backend.manifest.PluginManifest
import ca.oculair.baken.data.voice.backend.manifest.TurnTaking
import ca.oculair.baken.data.voice.backend.wire.BackendEndReason
import ca.oculair.baken.data.voice.backend.wire.BackendErrorCode
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventCodec
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.cancel
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement

/** The WebSocket subprotocol and contract version this client speaks. */
internal object ContractV1 {
    const val SUBPROTOCOL = "baken.voice-backend.v1"
    const val VERSION = 1
    val HOST = PartyIdentity("baken-host", "1.0.0")
}

/**
 * A [VoiceBackendPlugin] that speaks Voice Backend Plugin v1 to the plugin at [endpoint] (`ws://127.0.0.1:<port>/voice-backend/v1`):
 * one WebSocket per call, the `baken.voice-backend.v1` subprotocol, `hello` and `hello.ack`, JSON text frames, and a binary frame
 * after an audio header when the manifest places audio in binary. Reconnect and retry are the caller's decision; this opens one
 * socket per [connect]. [client] is owned by whoever built it.
 */
internal class ContractBackendPlugin(
    override val name: BackendName,
    private val endpoint: String,
    private val client: HttpClient,
) : VoiceBackendPlugin {
    override suspend fun connect(): BackendConnection {
        val session = try {
            client.webSocketSession(endpoint) { header(SUBPROTOCOL_HEADER, ContractV1.SUBPROTOCOL) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw BackendFailure(BackendErrorCode.BACKEND_UNAVAILABLE)
        }
        var connected = false
        try {
            return handshake(session).also { connected = true }
        } finally {
            if (!connected) session.cancel()
        }
    }

    private suspend fun handshake(session: DefaultClientWebSocketSession): ContractConnection {
        val ack = if (session.call.response.headers[SUBPROTOCOL_HEADER] == ContractV1.SUBPROTOCOL) exchange(session) else null
        val refused = if (ack == null) BackendErrorCode.BACKEND_UNAVAILABLE else refusal(ack)
        if (refused != null) throw BackendFailure(refused)
        return ContractConnection(session, checkNotNull(ack?.plugin), checkNotNull(ack?.manifest))
    }

    /** `hello`, then the plugin's first decodable answer; null when the socket ends first. */
    private suspend fun exchange(session: DefaultClientWebSocketSession): BackendEvent? {
        val hello = BackendEvent(type = BackendEventType.HELLO, contractVersions = listOf(ContractV1.VERSION), host = ContractV1.HOST)
        session.send(Frame.Text(WireCodec.encode(hello)))
        return WireCodec.readEvent(session)
    }

    /** Why [ack] cannot be the answer to `hello`, or null when it is a usable `hello.ack`. */
    private fun refusal(ack: BackendEvent): BackendErrorCode? {
        val manifest = ack.manifest
        return when {
            ack.type == BackendEventType.ERROR -> ack.error?.code ?: BackendErrorCode.BACKEND_ERROR
            !isCompleteAck(ack) || manifest == null -> BackendErrorCode.BACKEND_ERROR
            ack.contractVersion != ContractV1.VERSION -> BackendErrorCode.UNSUPPORTED_CONTRACT_VERSION
            manifest.usesAnUnknownHostChoice() -> BackendErrorCode.BACKEND_ERROR
            else -> null
        }
    }

    private fun isCompleteAck(ack: BackendEvent): Boolean =
        ack.type == BackendEventType.HELLO_ACK && ack.manifest != null && ack.plugin != null

    private companion object {
        const val SUBPROTOCOL_HEADER = "Sec-WebSocket-Protocol"
    }
}

/** A plugin whose native turn-taking or barge-in the host cannot serve is refused at connect, as the contract says for unknown values. */
private fun PluginManifest.usesAnUnknownHostChoice(): Boolean =
    mode == ManifestMode.UNKNOWN || turnTaking == TurnTaking.UNKNOWN || bargeIn == BargeInMode.UNKNOWN

private class ContractConnection(
    private val session: DefaultClientWebSocketSession,
    override val identity: PartyIdentity,
    override val manifest: PluginManifest,
) : BackendConnection {
    override suspend fun open(request: SessionOpen): BackendCall {
        val extensions = HostExtensions.negotiate(manifest, request)
        val open = try {
            SessionOpenBuilder(manifest, extensions).build(request)
        } catch (failure: BackendFailure) {
            session.cancel()
            throw failure
        }
        val outgoing = released(request, open)
        session.send(Frame.Text(WireCodec.encode(outgoing)))
        if (open.context != null) {
            val stage = if (outgoing.context == null) "sent_identity_only" else "sent"
            Telemetry.event("VoiceLiveRoutes", "live.context.$stage")
        }
        return ContractCall(session, manifest, extensions)
    }

    /** The frame to send: [open] as built, narrowed or refused by the caller's release decision. */
    private fun released(request: SessionOpen, open: BackendEvent): BackendEvent =
        // Asked now, after the handshake and immediately before the frame goes out, not when the request was assembled.
        when (request.release?.invoke() ?: ContextRelease.ALL) {
            ContextRelease.ALL -> open
            ContextRelease.IDENTITY_ONLY -> open.copy(context = null)
            ContextRelease.NOTHING -> {
                session.cancel()
                throw PreambleRejected()
            }
        }

    override fun close() {
        session.cancel()
    }
}

private class ContractCall(
    private val session: DefaultClientWebSocketSession,
    manifest: PluginManifest,
    override val extensions: Set<String>,
) : BackendCall {
    override val answerProgress: Boolean = "tools" in extensions && manifest.extensions.tools?.streamsAnswers == true
    private val audioIn = manifest.audioIn.transport
    private val audioOut = manifest.audioOut.transport
    private val writes = Mutex()

    @Volatile private var ready = false
    @Volatile private var ended = false

    override val events: Flow<BackendEvent> = flow {
        var last = 0L
        var pending: BackendEvent? = null
        for (frame in session.incoming) {
            val event = readEvent(frame, pending)
            pending = null
            if (event != null && awaitsBinary(event)) {
                pending = event
            } else if (event != null) {
                if (event.type == BackendEventType.SESSION_READY) ready = true
                event.tMs?.let { last = maxOf(last, it) }
                emit(event)
                if (event.type == BackendEventType.ENDED) {
                    ended = true
                    return@flow
                }
            }
        }
        if (!ended) emit(BackendEvent(type = BackendEventType.ENDED, tMs = last, reason = BackendEndReason.ERROR))
    }

    /** The event [frame] carries: JSON text, or the binary audio that completes the [header] before it. */
    private fun readEvent(frame: Frame, header: BackendEvent?): BackendEvent? = when (frame) {
        is Frame.Text -> WireCodec.decodeText(frame.readText())
        is Frame.Binary -> header?.copy(audio = Base64.encode(frame.readBytes()), bytes = null)
        else -> null
    }

    /** Whether [event] is a `reply.audio` header whose bytes follow in the next binary frame. */
    private fun awaitsBinary(event: BackendEvent): Boolean =
        event.type == BackendEventType.REPLY_AUDIO && event.audio == null && audioOut == AudioTransport.BINARY

    override suspend fun send(event: BackendEvent) {
        if (ended || !HostExtensions.allows(extensions, event)) return
        val isAudio = event.type == BackendEventType.AUDIO_IN
        if (isAudio && !ready) return
        val frames = frames(event, binaryAudio = isAudio && audioIn == AudioTransport.BINARY)
        writes.withLock { if (admitted()) frames.forEach { session.send(it) } }
    }

    /** The frames [event] goes out as: one JSON text frame, or with [binaryAudio] a header and then the audio's bytes. */
    private fun frames(event: BackendEvent, binaryAudio: Boolean): List<Frame> {
        val audio = event.audio?.takeIf { binaryAudio } ?: return listOf(Frame.Text(WireCodec.encode(event)))
        val bytes = Base64.decode(audio)
        return listOf(Frame.Text(WireCodec.encode(event.copy(audio = null, bytes = bytes.size))), Frame.Binary(true, bytes))
    }

    /** Whether the caller's [WriteCondition], if any, still admits its write now that the write's turn came; caller holds the lock. */
    private suspend fun admitted(): Boolean = currentCoroutineContext()[WriteCondition]?.admits() != false

    override suspend fun end(reason: BackendEndReason) {
        if (ended) return
        send(BackendEvent(type = BackendEventType.END, reason = reason))
    }

    override fun close() {
        session.cancel()
    }
}

/**
 * A condition a host write must still meet when its turn in the call's write order comes: the backend checks it under its write
 * lock, right before the frame is enqueued, and drops the write when it no longer holds (a streamed answer chunk a barge-in
 * overtook while the chunk waited for that turn). [refused] tells the writer afterwards. A backend without a write order ignores it.
 */
internal class WriteCondition(private val condition: () -> Boolean) : AbstractCoroutineContextElement(WriteCondition) {
    @Volatile var refused: Boolean = false
        private set

    fun admits(): Boolean = condition().also { if (!it) refused = true }

    companion object Key : CoroutineContext.Key<WriteCondition>
}

/** The one place JSON text becomes a [BackendEvent] and back. A frame that is not a valid event is dropped, never fatal. */
internal object WireCodec {
    private val json = LettaJson.wire

    fun encode(event: BackendEvent): String = json.encodeToString(BackendEvent.serializer(), event)

    /** [text] as an event; null for anything that is not a JSON object with a `type` (readers ignore what they cannot read). */
    fun decodeText(text: String): BackendEvent? = try {
        val frame: JsonElement = json.parseToJsonElement(text)
        BackendEventCodec.decode(json, frame).takeIf { it.type != BackendEventType.UNKNOWN }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** The next decodable event of [session], skipping frames that are not one; null when the socket ends first. */
    suspend fun readEvent(session: DefaultClientWebSocketSession): BackendEvent? {
        for (frame in session.incoming) {
            if (frame is Frame.Text) decodeText(frame.readText())?.let { return it }
        }
        return null
    }
}
