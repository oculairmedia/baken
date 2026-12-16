package com.letta.mobile.data.voice.alba.frame

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.alba.wire.AlbaText
import kotlinx.serialization.Serializable

/** The JSON header of a seed frame. */
@Serializable
data class SeedMeta(
    /** The seed format version (1). */
    val v: Int,
    /** The PCM sample rate (24000). */
    val sr: Int,
    /** The triage request id. */
    val rid: String,
    /** What the user said. */
    val transcript: AlbaText,
    /** The triage route. */
    val route: String,
    /** The triage reason. */
    val why: String,
    /** The previous exchange. */
    val context: AlbaText? = null,
)

/**
 * The seed frame the sidecar sends the duplex server before the handshake: `0x09`, a four-byte
 * big-endian JSON length, the JSON header, then 24 kHz mono int16 little-endian PCM. A phone neither
 * sends nor receives it; it is modelled so the contract's fixture and fake servers can speak it.
 */
class SeedFrame(
    /** The header. */
    val meta: SeedMeta,
    /** The PCM bytes. */
    val pcm: ByteArray,
) {
    override fun toString(): String = "SeedFrame(rid=${meta.rid}, pcmBytes=${pcm.size})"

    /** Encoding and decoding. */
    companion object {
        private const val LENGTH_BYTES = 4
        private const val BYTE_MASK = 0xFF
        private const val BYTE_BITS = 8

        /** The message for [frame]. */
        fun encode(frame: SeedFrame): ByteArray {
            val header = LettaJson.wire.encodeToString(SeedMeta.serializer(), frame.meta).encodeToByteArray()
            val out = ByteArray(1 + LENGTH_BYTES + header.size + frame.pcm.size)
            out[0] = AlbaFrameCodec.KIND_SEED.toByte()
            repeat(LENGTH_BYTES) { out[1 + it] = (header.size shr (BYTE_BITS * (LENGTH_BYTES - 1 - it))).toByte() }
            header.copyInto(out, 1 + LENGTH_BYTES)
            frame.pcm.copyInto(out, 1 + LENGTH_BYTES + header.size)
            return out
        }

        /** The frame in [message], or null when it is not a well-formed seed. */
        fun decode(message: ByteArray): SeedFrame? {
            if (message.size < 1 + LENGTH_BYTES || (message[0].toInt() and BYTE_MASK) != AlbaFrameCodec.KIND_SEED) return null
            var length = 0
            repeat(LENGTH_BYTES) { length = (length shl BYTE_BITS) or (message[1 + it].toInt() and BYTE_MASK) }
            val end = 1 + LENGTH_BYTES + length
            if (length < 0 || end > message.size) return null
            val meta = runCatching {
                LettaJson.wire.decodeFromString(SeedMeta.serializer(), message.copyOfRange(1 + LENGTH_BYTES, end).decodeToString())
            }.getOrNull() ?: return null
            return SeedFrame(meta, message.copyOfRange(end, message.size))
        }
    }
}
