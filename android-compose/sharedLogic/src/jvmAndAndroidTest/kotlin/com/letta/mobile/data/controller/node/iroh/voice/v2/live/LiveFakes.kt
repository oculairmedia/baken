package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceItemId
import com.letta.mobile.data.voice.live.LiveVoiceSampleRange
import com.letta.mobile.data.voice.live.LiveVoiceSession
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
}

/** Opens [FakeDuplexLink]s, or refuses as scripted; records the persona each call was opened with. */
internal class FakeDuplexConnector : DuplexConnector {
    /** Every link opened, in order. */
    val links = CopyOnWriteArrayList<FakeDuplexLink>()

    /** The personas calls were opened with. */
    val personas = CopyOnWriteArrayList<DuplexPersona>()

    /** When set, opening fails with it. */
    @Volatile var failure: VoiceV2Failure? = null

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
    fun playback(epoch: Long, frameSeconds: Double = FRAME_SECONDS): DuplexFrame = event {
        put("type", "playback")
        put("epoch", epoch)
        put("frame_s", frameSeconds)
    }

    /** `flush` of the stream-second range `[from, to)`. */
    fun flush(epoch: Long, from: Double, to: Double): DuplexFrame = event {
        put("type", "flush")
        put("epoch", epoch)
        put("turn", 1)
        put("from", from)
        put("to", to)
    }

    /** A `helper` progress event: [what] is `paused`, `resumed`, `interrupted`, `played`, ... */
    fun helper(what: String): DuplexFrame = event {
        put("type", "helper")
        put("what", what)
    }

    private fun event(body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): DuplexFrame =
        DuplexFrame.Event(buildJsonObject(body))

    const val FRAME_SECONDS: Double = 0.08
}

/**
 * The shared scripted-server vocabulary of the live-session laws: what the model on the other side does. A PersonaPlex session
 * is driven through frames on a [FakeDuplexLink]; the fake session is driven directly.
 */
internal interface LiveServer {
    /** The model finished loading its prompts: audio may flow. */
    fun handshake()

    /** The model says [audio], with [text] shown beside it when given. */
    fun speak(audio: ByteArray, text: String? = null)

    /** The model finished its response. */
    fun responseDone()

    /** The model tells the client to discard the output sample range `[from, to)`; both are multiples of 24 000 here. */
    fun flush(from: Long, to: Long)

    /** The model fails. */
    fun fail()

    /** The model's socket ends without a word. */
    fun hangUp()

    /** The audio the host forwarded to the model, in order. */
    fun received(): List<ByteArray>
}

/** A [LiveServer] over a [FakeDuplexLink]. */
internal class LinkServer(private val link: FakeDuplexLink) : LiveServer {
    override fun handshake() = link.push(DuplexFrame.Handshake)

    override fun speak(audio: ByteArray, text: String?) {
        link.push(DuplexFrame.Audio(audio))
        text?.let { link.push(DuplexFrame.Text(it)) }
    }

    override fun responseDone() = link.push(ServerEvents.helper("played"))

    override fun flush(from: Long, to: Long) =
        link.push(ServerEvents.flush(epoch = 1, from = from / RATE, to = to / RATE))

    override fun fail() = link.push(DuplexFrame.Error)

    override fun hangUp() = link.hangUp()

    override fun received(): List<ByteArray> = link.sent.filterIsInstance<DuplexFrame.Audio>().map { it.bytes }

    private companion object {
        const val RATE = 24_000.0
    }
}

/**
 * A minimal [LiveVoiceSession] that follows the session contract directly, with no wire: the fake subject of the laws. It is
 * deliberately simple; it exists so the laws are proven to be about the contract and not about PersonaPlex.
 */
internal class FakeLiveVoiceSession : LiveVoiceSession, LiveServer {
    private val out = Channel<LiveVoiceEvent>(Channel.UNLIMITED)
    private val audioIn = CopyOnWriteArrayList<ByteArray>()
    private var ready = false
    private var item = 1
    private var ended = false

    override val events: Flow<LiveVoiceEvent> = out.receiveAsFlow()

    override suspend fun send(command: LiveVoiceCommand) {
        when (command) {
            is LiveVoiceCommand.AppendAudio -> if (ready) audioIn += command.audio
            LiveVoiceCommand.End -> end()
            else -> Unit
        }
    }

    override suspend fun close() {
        out.close()
    }

    private fun end(error: VoiceErrorCode? = null) {
        if (ended) return
        ended = true
        error?.let { out.trySend(LiveVoiceEvent.Error(it)) }
        out.trySend(LiveVoiceEvent.Ended)
        out.close()
    }

    override fun handshake() {
        ready = true
        out.trySend(LiveVoiceEvent.Ready)
    }

    override fun speak(audio: ByteArray, text: String?) {
        out.trySend(LiveVoiceEvent.AudioDelta(LiveVoiceItemId("item-$item"), audio))
        text?.let { out.trySend(LiveVoiceEvent.TextDelta(LiveVoiceItemId("item-$item"), it)) }
    }

    override fun responseDone() {
        out.trySend(LiveVoiceEvent.ResponseDone)
        item++
    }

    override fun flush(from: Long, to: Long) {
        out.trySend(LiveVoiceEvent.Flush(LiveVoiceSampleRange(SamplePosition(from), SamplePosition(to))))
    }

    override fun fail() = end(VoiceErrorCode.ENGINE_FAILED)

    override fun hangUp() = end()

    override fun received(): List<ByteArray> = audioIn.toList()
}

/** Collects the next [count] events of [this] within a bound, so a law that expects events never hangs. */
internal suspend fun LiveVoiceSession.next(count: Int): List<LiveVoiceEvent> =
    withTimeout(EVENT_TIMEOUT_MS) { events.let { flow -> collectFirst(flow, count) } }

private suspend fun collectFirst(flow: Flow<LiveVoiceEvent>, count: Int): List<LiveVoiceEvent> {
    val taken = ArrayList<LiveVoiceEvent>(count)
    if (count == 0) return taken
    kotlinx.coroutines.flow.flow {
        flow.collect { emit(it) }
    }.let { source ->
        source.take(count).collect { taken += it }
    }
    return taken
}

/** The events until the session ends. */
internal suspend fun LiveVoiceSession.untilEnd(): List<LiveVoiceEvent> =
    withTimeout(EVENT_TIMEOUT_MS) { val all = ArrayList<LiveVoiceEvent>(); events.collect { all += it }; all }

/** The wire JSON for a plain event, for the bridge's tests. */
internal fun frameOf(type: String): JsonObject = buildJsonObject { put("type", type) }

private const val EVENT_TIMEOUT_MS = 3_000L
