package com.letta.mobile.data.voice.alba.frame

import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.HelperRequestId
import com.letta.mobile.data.voice.alba.wire.PlaybackEpoch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement

/** A range of stream seconds, `[from, to)`. */
data class StreamRange(
    /** Start, inclusive. */
    val from: Double,
    /** End, exclusive. */
    val to: Double,
) {
    /** Whether [second] lies inside the range. */
    operator fun contains(second: Double): Boolean = second >= from && second < to
}

/** A [StreamRange] as the two-number array the wire uses. */
internal object StreamRangeSerializer : KSerializer<StreamRange> {
    private val pair = ListSerializer(Double.serializer())
    override val descriptor: SerialDescriptor = pair.descriptor

    override fun serialize(encoder: Encoder, value: StreamRange) = pair.serialize(encoder, listOf(value.from, value.to))

    override fun deserialize(decoder: Decoder): StreamRange {
        val values = pair.deserialize(decoder)
        require(values.size == 2) { "A stream range has two numbers" }
        return StreamRange(values[0], values[1])
    }
}

/** The body of a `0x08` playback acknowledgment. */
@Serializable
data class PlaybackAck(
    /** The call's playback epoch. */
    val epoch: PlaybackEpoch,
    /** Stream seconds consumed: played plus dropped plus flushed. */
    val pos: Double,
    /** Stream seconds actually played to the speaker. */
    val played: Double,
    /** Ranges dropped (underrun, overflow) or flushed since the previous ack. */
    val drops: List<@Serializable(with = StreamRangeSerializer::class) StreamRange>,
    /** Seconds still buffered. */
    val buf: Double,
)

/**
 * The client's answer to a delegated turn. Exactly one of [answer] and [error] is set.
 * [turn] repeats the delegate event's turn text exactly.
 */
@Serializable
data class DelegateAnswer(
    /** The request id of the delegate event. */
    val id: HelperRequestId,
    /** The turn text, exactly as the event carried it. */
    val turn: AlbaText,
    /** The answer to speak. */
    val answer: AlbaText? = null,
    /** Why there is no answer. */
    val error: String? = null,
)

/** One binary WebSocket message of the duplex call: a kind byte and its payload. */
sealed interface AlbaFrame {
    /** `0x00`: the server is ready; send no audio before it. */
    data object Handshake : AlbaFrame

    /** `0x01`: Ogg/Opus bytes (mic when sent, Alba's voice when received). */
    class Audio(
        /** The bytes. */
        val bytes: ByteArray,
    ) : AlbaFrame {
        override fun toString(): String = "Audio(bytes=${bytes.size})"
    }

    /** `0x02`: a piece of what the model is saying, display only. */
    data class Text(
        /** The piece. */
        val text: AlbaText,
    ) : AlbaFrame

    /** `0x03`: a reserved control byte the server ignores. */
    data class Control(
        /** The control code. */
        val code: Int,
    ) : AlbaFrame

    /** `0x04`: opaque JSON metadata. */
    data class Metadata(
        /** The value. */
        val json: JsonElement,
    ) : AlbaFrame

    /** `0x05`: a server error; [com.letta.mobile.data.voice.alba.wire.AlbaWire.BUSY_TEXT] means another call is active. */
    data class Error(
        /** The error text. */
        val message: String,
    ) : AlbaFrame

    /** `0x06`: keepalive. */
    data object Ping : AlbaFrame

    /** `0x07`: a JSON event. */
    data class Event(
        /** The event. */
        val event: AlbaEvent,
    ) : AlbaFrame

    /** `0x08`: a playback acknowledgment (sent by the client). */
    data class Ack(
        /** The acknowledgment. */
        val ack: PlaybackAck,
    ) : AlbaFrame

    /** The delegate answer (sent by the client); its kind byte is the codec's `delegateKind`. */
    data class Delegate(
        /** The answer. */
        val answer: DelegateAnswer,
    ) : AlbaFrame

    /** A kind this client does not know, or a payload it could not read; kept, never thrown. */
    class Unknown(
        /** The kind byte, or -1 for an empty message. */
        val kind: Int,
        /** The payload after the kind byte. */
        val payload: ByteArray,
    ) : AlbaFrame {
        override fun toString(): String = "Unknown(kind=$kind, bytes=${payload.size})"
    }
}
