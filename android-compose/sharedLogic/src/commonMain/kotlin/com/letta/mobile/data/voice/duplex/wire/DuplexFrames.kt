package com.letta.mobile.data.voice.duplex.wire

import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One binary WebSocket message of the duplex voice protocol: its first byte is the kind, the rest
 * is the payload. Kinds this client does not know decode to [Unknown] and are ignored, never fatal.
 * Its [toString] never prints audio or text.
 */
sealed interface DuplexFrame {
    /** `0x00`: the server loaded its prompts; audio may flow from now on. */
    data object Handshake : DuplexFrame

    /** `0x01`: Ogg/Opus stream bytes (24 kHz mono). */
    class Audio(
        /** The Ogg bytes; never log them. */
        val bytes: ByteArray,
    ) : DuplexFrame {
        override fun toString(): String = "Audio(bytes=${bytes.size})"
    }

    /** `0x02`: a piece of the text the model is saying, for display only. */
    class Text(
        /** The words; never log them. */
        val text: String,
    ) : DuplexFrame {
        override fun toString(): String = "Text(chars=${text.length})"
    }

    /** `0x05`: a server error; [BUSY] means another call holds the server. */
    data class Error(
        /** The server's message. */
        val message: String,
    ) : DuplexFrame {
        /** Whether the server refused because it already serves a call. */
        val busy: Boolean get() = message.trim().equals(BUSY, ignoreCase = true)
    }

    /** `0x06`: a keepalive. */
    data object Ping : DuplexFrame

    /** `0x07`: a JSON event, see [DuplexEvent]. */
    data class Event(
        /** The decoded event. */
        val event: DuplexEvent,
    ) : DuplexFrame

    /** A kind this client does not handle (including the reserved `0x03`); ignored. */
    data class Unknown(
        /** The kind byte. */
        val kind: Int,
    ) : DuplexFrame
}

/** The server's busy message. */
const val BUSY: String = "busy"

/** The kind bytes of the duplex protocol. */
object DuplexKinds {
    /** Server handshake. */
    const val HANDSHAKE: Int = 0x00

    /** Audio, both directions. */
    const val AUDIO: Int = 0x01

    /** Model text. */
    const val TEXT: Int = 0x02

    /** Server error. */
    const val ERROR: Int = 0x05

    /** Server keepalive. */
    const val PING: Int = 0x06

    /** Server JSON event. */
    const val EVENT: Int = 0x07

    /** Client playback acknowledgment. */
    const val ACK: Int = 0x08

    /** Client answer to a delegated question. */
    const val DELEGATE_REPLY: Int = 0x09
}

/** Encodes client frames and decodes server frames. */
object DuplexFrameCodec {
    /** The frame in [message]; null for an empty message. A malformed event decodes to [DuplexEvent.Other]. */
    fun decode(message: ByteArray): DuplexFrame? {
        if (message.isEmpty()) return null
        val payload = message.copyOfRange(1, message.size)
        return when (val kind = message[0].toInt() and BYTE_MASK) {
            DuplexKinds.HANDSHAKE -> DuplexFrame.Handshake
            DuplexKinds.AUDIO -> DuplexFrame.Audio(payload)
            DuplexKinds.TEXT -> DuplexFrame.Text(payload.decodeToString())
            DuplexKinds.ERROR -> DuplexFrame.Error(payload.decodeToString())
            DuplexKinds.PING -> DuplexFrame.Ping
            DuplexKinds.EVENT -> DuplexFrame.Event(parseDuplexEvent(payload.decodeToString()))
            else -> DuplexFrame.Unknown(kind)
        }
    }

    /** A `0x01` frame carrying [ogg] bytes of the microphone stream. */
    fun audio(ogg: ByteArray): ByteArray = prefixed(DuplexKinds.AUDIO, ogg)

    /** A `0x08` playback acknowledgment for [ack]. */
    fun ack(ack: PlaybackAck): ByteArray {
        val json = buildJsonObject {
            put("epoch", ack.epoch.value)
            put("pos", ack.positionSeconds)
            put("played", ack.playedSeconds)
            put(
                "drops",
                buildJsonArray {
                    ack.dropsSeconds.forEach { (from, to) ->
                        add(buildJsonArray { add(JsonPrimitive(from)); add(JsonPrimitive(to)) })
                    }
                },
            )
            put("buf", ack.bufferedSeconds)
        }
        return json(DuplexKinds.ACK, json)
    }

    /** A `0x09` frame answering delegation [id] of [turn] with [answer]. */
    fun delegateAnswer(id: DelegationId, turn: DuplexTurn, answer: String): ByteArray =
        json(DuplexKinds.DELEGATE_REPLY, buildJsonObject { put("id", id.value); put("turn", turn.value); put("answer", answer) })

    /** A `0x09` frame reporting that delegation [id] of [turn] failed for [reason]. */
    fun delegateError(id: DelegationId, turn: DuplexTurn, reason: String): ByteArray =
        json(DuplexKinds.DELEGATE_REPLY, buildJsonObject { put("id", id.value); put("turn", turn.value); put("error", reason) })

    private fun json(kind: Int, body: JsonObject): ByteArray =
        prefixed(kind, LettaJson.wire.encodeToString(JsonObject.serializer(), body).encodeToByteArray())

    private fun prefixed(kind: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + 1)
        out[0] = kind.toByte()
        payload.copyInto(out, 1)
        return out
    }

    private const val BYTE_MASK = 0xFF
}

/**
 * One playback acknowledgment, in stream seconds counted from the call's start: everything
 * consumed ([positionSeconds], played plus dropped or flushed), what was actually played to the
 * speaker, the ranges dropped or flushed since the previous one, and what is still buffered.
 */
data class PlaybackAck(
    /** The epoch the server announced for this call. */
    val epoch: PlaybackEpoch,
    /** Stream seconds consumed. */
    val positionSeconds: Double,
    /** Stream seconds played. */
    val playedSeconds: Double,
    /** Ranges `[from, to)` dropped or flushed since the previous acknowledgment. */
    val dropsSeconds: List<Pair<Double, Double>>,
    /** Seconds still buffered on the device. */
    val bufferedSeconds: Double,
)
