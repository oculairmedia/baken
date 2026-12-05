package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.model.AgentId
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * One binary frame of a full-duplex model server's call socket (PersonaPlex/Moshi at `/api/chat`): its first byte is
 * the kind and the rest the payload. Audio and text are the person's call: never log or keep them.
 */
internal sealed interface DuplexFrame {
    /** `0x00`: the voice and persona prompts are loaded; audio may flow. */
    data object Handshake : DuplexFrame

    /** `0x01`: Ogg/Opus stream bytes, 24 kHz mono, in both directions. */
    class Audio(val bytes: ByteArray) : DuplexFrame {
        override fun toString(): String = "Audio(bytes=${bytes.size})"
    }

    /** `0x02`: the text the model is saying, display only. */
    class Text(val text: String) : DuplexFrame {
        override fun toString(): String = "Text(chars=${text.length})"
    }

    /** `0x05`: the server's error. Carries no text here. */
    data object Error : DuplexFrame

    /** `0x06`: keepalive. */
    data object Ping : DuplexFrame

    /** `0x07`: a JSON event for the page (playback epoch, flush, helper progress). */
    class Event(val json: JsonObject) : DuplexFrame {
        override fun toString(): String = "Event(keys=${json.keys})"
    }

    /** `0x08`: a JSON playback acknowledgment, client to server. */
    class Ack(val json: JsonObject) : DuplexFrame {
        override fun toString(): String = "Ack(keys=${json.keys})"
    }

    /** A kind this build does not know, or a frame that is malformed: ignored, never fatal. */
    data object Unknown : DuplexFrame
}

/** The kind byte of every [DuplexFrame] and its payload codec. The only place the kind bytes appear. */
internal object DuplexWire {
    /** Kind of [DuplexFrame.Handshake]. */
    const val KIND_HANDSHAKE: Int = 0x00

    /** Kind of [DuplexFrame.Audio]. */
    const val KIND_AUDIO: Int = 0x01

    /** Kind of [DuplexFrame.Text]. */
    const val KIND_TEXT: Int = 0x02

    /** Kind of [DuplexFrame.Error]. */
    const val KIND_ERROR: Int = 0x05

    /** Kind of [DuplexFrame.Ping]. */
    const val KIND_PING: Int = 0x06

    /** Kind of [DuplexFrame.Event]. */
    const val KIND_EVENT: Int = 0x07

    /** Kind of [DuplexFrame.Ack]. */
    const val KIND_ACK: Int = 0x08

    private const val BYTE_MASK = 0xFF

    /** The frame [message] carries; an empty or unknown or malformed message is [DuplexFrame.Unknown]. */
    fun decode(message: ByteArray): DuplexFrame {
        if (message.isEmpty()) return DuplexFrame.Unknown
        val payload = message.copyOfRange(1, message.size)
        return when (message[0].toInt() and BYTE_MASK) {
            KIND_HANDSHAKE -> DuplexFrame.Handshake
            KIND_AUDIO -> DuplexFrame.Audio(payload)
            KIND_TEXT -> DuplexFrame.Text(payload.decodeToString())
            KIND_ERROR -> DuplexFrame.Error
            KIND_PING -> DuplexFrame.Ping
            KIND_EVENT -> json(payload)?.let { DuplexFrame.Event(it) } ?: DuplexFrame.Unknown
            else -> DuplexFrame.Unknown
        }
    }

    /** [frame] as one socket message, or null for a frame that is never sent (server to client kinds, [DuplexFrame.Unknown]). */
    fun encode(frame: DuplexFrame): ByteArray? = when (frame) {
        is DuplexFrame.Audio -> byteArrayOf(KIND_AUDIO.toByte()) + frame.bytes
        is DuplexFrame.Ack -> byteArrayOf(KIND_ACK.toByte()) + frame.json.toString().encodeToByteArray()
        else -> null
    }

    private fun json(payload: ByteArray): JsonObject? =
        runCatching { Json.parseToJsonElement(payload.decodeToString()) as? JsonObject }.getOrNull()
}

/** What the model's call is opened with: the voice sample and the persona text, both chosen by the host, never a client. */
internal class DuplexPersona(
    /** The name of the voice prompt file the server holds (for example `alba.wav`). */
    val voicePrompt: String,
    /** The persona text. */
    val textPrompt: String,
) {
    override fun toString(): String = "DuplexPersona(voice=$voicePrompt, personaChars=${textPrompt.length})"
}

/** Where the host gets the persona of the call for an agent (read from the agent's memory on the host; never from a request). */
internal fun interface DuplexPersonas {
    /** The persona for [agent] (null: the host's default). */
    suspend fun personaFor(agent: AgentId?): DuplexPersona
}

/** One open call socket to a duplex model server. */
internal interface DuplexLink {
    /** The server's frames in order; completes when the socket ends. */
    val incoming: Flow<DuplexFrame>

    /** Sends [frame] (audio or an ack) in order. Frames that are never sent are ignored. */
    suspend fun send(frame: DuplexFrame)

    /** Closes the socket; idempotent. */
    suspend fun close()
}

/** Opens call sockets to a duplex model server. */
internal fun interface DuplexConnector {
    /**
     * Opens a call with [persona]. Throws [com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal]:
     * `voice.upstream_unreachable` when the server cannot be reached, `voice.busy` when it refuses a second call.
     */
    suspend fun open(persona: DuplexPersona): DuplexLink
}
