package com.letta.mobile.data.voice.host.v2.live

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.base.CallSample

/** The kind byte of a call-stream frame payload. */
enum class CallFrameKind(
    /** The byte on the wire. */
    val byte: Byte,
) {
    /** Client microphone audio: position then one packet. */
    AUDIO_UP(0x01),

    /** Host audio: position then one packet. */
    AUDIO_DOWN(0x02),

    /** A UTF-8 JSON control message. */
    CONTROL(0x10),
}

/** One decoded call-stream frame payload (the length prefix belongs to the transport's frame codec). */
sealed interface CallFrame {
    /** One audio packet at [position] (samples on its stream's timeline). Prints no audio. */
    class Audio(
        /** [CallFrameKind.AUDIO_UP] or [CallFrameKind.AUDIO_DOWN]. */
        val kind: CallFrameKind,
        /** Index of the packet's first sample. */
        val position: CallSample,
        /** One codec packet. */
        val packet: ByteArray,
    ) : CallFrame {
        override fun toString(): String = "Audio(kind=$kind, position=${position.value}, bytes=${packet.size})"
    }

    /** A control message, still JSON text. */
    data class Control(
        /** The JSON object. */
        val json: String,
    ) : CallFrame

    /** A kind this client does not know; the frame is ignored, never fatal. */
    data class Unknown(
        /** The kind byte. */
        val kind: Byte,
    ) : CallFrame
}

/** Encodes and decodes call-stream frame payloads: `kind (1 byte) + body`, audio bodies `position u64 big-endian + packet`. */
object CallStreamCodec {
    private const val POSITION_BYTES = 8
    private const val BYTE_MASK = 0xFFL

    /** The payload of an audio frame. */
    fun encodeAudio(kind: CallFrameKind, position: CallSample, packet: ByteArray): ByteArray {
        require(kind != CallFrameKind.CONTROL) { "Not an audio kind." }
        val out = ByteArray(1 + POSITION_BYTES + packet.size)
        out[0] = kind.byte
        for (i in 0 until POSITION_BYTES) {
            out[1 + i] = ((position.value ushr (8 * (POSITION_BYTES - 1 - i))) and BYTE_MASK).toByte()
        }
        packet.copyInto(out, 1 + POSITION_BYTES)
        return out
    }

    /** The payload of a control frame carrying [json]. */
    fun encodeControl(json: String): ByteArray = byteArrayOf(CallFrameKind.CONTROL.byte) + json.encodeToByteArray()

    /** The payload of a client control message. */
    fun encodeControl(message: CallClientMessage): ByteArray = encodeControl(LettaJson.wire.encodeToString(CallClientMessage.serializer(), message))

    /** Decodes one payload; null when it is empty or an audio frame is shorter than its header. */
    fun decode(payload: ByteArray): CallFrame? {
        if (payload.isEmpty()) return null
        val kind = payload[0]
        return when (kind) {
            CallFrameKind.CONTROL.byte -> CallFrame.Control(payload.decodeToString(1, payload.size))
            CallFrameKind.AUDIO_UP.byte, CallFrameKind.AUDIO_DOWN.byte -> {
                if (payload.size < 1 + POSITION_BYTES) return null
                var position = 0L
                for (i in 0 until POSITION_BYTES) position = (position shl 8) or (payload[1 + i].toLong() and BYTE_MASK)
                if (position < 0) return null
                val frameKind = if (kind == CallFrameKind.AUDIO_UP.byte) CallFrameKind.AUDIO_UP else CallFrameKind.AUDIO_DOWN
                CallFrame.Audio(frameKind, CallSample(position), payload.copyOfRange(1 + POSITION_BYTES, payload.size))
            }
            else -> CallFrame.Unknown(kind)
        }
    }
}
