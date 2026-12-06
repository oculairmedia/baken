package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.audio.opus.OpusDecoder
import com.letta.mobile.data.voice.audio.opus.OpusEncoder
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.live.LiveClientEvents
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveSession
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An "Opus" codec for tests whose stream bytes are the PCM itself (little-endian 16-bit), so a law can tell which samples went
 * where without a native codec. Real Opus is the platform's ([OpusCodec]); this checks the adapter's framing, not compression.
 */
internal object PassThroughOpus : OpusCodec {
    override fun newDecoder(sampleRateHz: Int): OpusDecoder = object : OpusDecoder {
        override fun decode(bytes: ByteArray): ShortArray = pcm16ToShorts(bytes)
        override fun finish(): ShortArray = ShortArray(0)
        override fun close() = Unit
    }

    override fun newEncoder(sampleRateHz: Int, frameMs: Int): OpusEncoder = object : OpusEncoder {
        override fun encode(pcm: ShortArray): ByteArray = shortsToPcm16(pcm)
        override fun finish(): ByteArray = ByteArray(0)
        override fun close() = Unit
    }
}

/** A duplex socket whose server side the test scripts: frames pushed with [push] arrive as the server's, sends are recorded. */
internal class FakeDuplexLink : DuplexLink {
    private val frames = Channel<DuplexFrame>(Channel.UNLIMITED)

    /** Everything the host sent the server, in order. */
    val sent = CopyOnWriteArrayList<DuplexFrame>()

    @Volatile var closed = false
        private set

    override val incoming: Flow<DuplexFrame> = frames.receiveAsFlow()

    override suspend fun send(frame: DuplexFrame) {
        if (DuplexWire.encode(frame) != null) sent += frame
    }

    override suspend fun close() {
        closed = true
        frames.close()
    }

    /** The server sends [frame]. */
    fun push(frame: DuplexFrame) {
        frames.trySend(frame)
    }

    /** The server's socket ends. */
    fun hangUp() {
        frames.close()
    }

    /** The audio the host forwarded to the server, as PCM samples (the pass-through codec's bytes). */
    fun audioSamples(): List<Short> = sent.filterIsInstance<DuplexFrame.Audio>().flatMap { pcm16ToShorts(it.bytes).toList() }

    /** The playback acks the host sent, in order. */
    fun acks(): List<DuplexFrame.Ack> = sent.filterIsInstance<DuplexFrame.Ack>()
}

/** Opens [FakeDuplexLink]s, or refuses as scripted; records the persona each call was opened with. */
internal class FakeDuplexConnector : DuplexConnector {
    /** Every link opened, in order. */
    val links = CopyOnWriteArrayList<FakeDuplexLink>()

    /** The personas calls were opened with. */
    val personas = CopyOnWriteArrayList<DuplexPersona>()

    /** When set, opening fails with it. */
    @Volatile var failure: HostVoiceErrorCode? = null

    override suspend fun open(persona: DuplexPersona): DuplexLink {
        failure?.let { throw VoiceV2Refusal(it) }
        personas += persona
        return FakeDuplexLink().also { links += it }
    }
}

/** Personas for tests: the agent's name in the text, so a law can tell whose persona a call got. */
internal class FakePersonas : DuplexPersonas {
    override suspend fun personaFor(agent: AgentId?): DuplexPersona = DuplexPersona("alba.wav", "persona of ${agent?.value ?: "default"}")
}

/** The server frames a scripted PersonaPlex server sends, as the real server's JSON events. */
internal object ServerEvents {
    /** `{"type":"playback","epoch":N,"frame_s":0.08}`, sent once after the handshake. */
    fun playback(epoch: Long): DuplexFrame = event {
        put("type", "playback")
        put("epoch", epoch)
        put("frame_s", FRAME_SECONDS)
    }

    /** A confirmed interruption. */
    fun flush(): DuplexFrame = event {
        put("type", "flush")
        put("epoch", 1)
        put("turn", 1)
        put("from", 1.0)
        put("to", 2.0)
    }

    /** A `helper` progress event of helper [id]: [what] is `checking`, `ready`, `played`, ... */
    fun helper(id: String, what: String, answer: String? = null): DuplexFrame = event {
        put("type", "helper")
        put("id", id)
        put("what", what)
        put("kind", "lookup")
        answer?.let { put("answer", it) }
    }

    private fun event(body: JsonObjectBuilder.() -> Unit): DuplexFrame = DuplexFrame.Event(buildJsonObject(body))

    private const val FRAME_SECONDS = 0.08
}

/** PCM of [samples] samples of value [value], as the server's audio frame through the pass-through codec. */
internal fun serverAudio(samples: Int, value: Short = 1): DuplexFrame.Audio =
    DuplexFrame.Audio(shortsToPcm16(ShortArray(samples) { value }))

/** A client `input_audio_buffer.append` of [samples] samples of value [value]. */
internal fun micAudio(samples: Int, value: Short = 3): LiveEvent =
    LiveClientEvents.append(Base64.encode(shortsToPcm16(ShortArray(samples) { value })))

/** The next [count] events, within a bound so a law that expects events never hangs. */
internal suspend fun LiveSession.next(count: Int): List<LiveEvent> = withTimeout(EVENT_TIMEOUT_MS) { events.take(count).toList() }

/** The events until the session ends. */
internal suspend fun LiveSession.untilEnd(): List<LiveEvent> = withTimeout(EVENT_TIMEOUT_MS) { events.toList() }

/** The types of [events]. */
internal fun types(events: List<LiveEvent>): List<LiveEventType> = events.map { it.type }

private const val EVENT_TIMEOUT_MS = 3_000L
