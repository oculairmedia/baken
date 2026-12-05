package com.letta.mobile.data.voice.live.capture

import com.letta.mobile.data.voice.audio.PcmFormat

/**
 * Collects little-endian 16-bit mono PCM across arbitrary capture chunk boundaries into whole blocks
 * of [blockSamples], the unit the Opus encoder takes. A sample split between two chunks is joined.
 */
internal class PcmBlocker(private val blockSamples: Int) {
    private val block = ShortArray(blockSamples)
    private var count = 0
    private var low = -1

    init {
        require(blockSamples > 0) { "A block holds at least one sample" }
    }

    /** Samples held that do not yet fill a block. */
    val pending: Int get() = count

    /** Adds [bytes] and calls [emit] with a fresh copy of each block they complete, in order. */
    suspend fun append(bytes: ByteArray, emit: suspend (ShortArray) -> Unit) {
        for (byte in bytes) {
            if (low < 0) {
                low = byte.toInt() and BYTE_MASK
                continue
            }
            block[count++] = (low or (byte.toInt() shl BYTE_BITS)).toShort()
            low = -1
            if (count == blockSamples) {
                count = 0
                emit(block.copyOf())
            }
        }
    }

    /**
     * Takes the samples held short of a block as one whole block padded with silence, or null when
     * none are held. A dangling half sample is dropped.
     */
    fun drain(): ShortArray? {
        low = -1
        if (count == 0) return null
        val padded = ShortArray(blockSamples)
        block.copyInto(padded, endIndex = count)
        count = 0
        return padded
    }

    private companion object {
        const val BYTE_MASK = 0xff
        const val BYTE_BITS = 8
    }
}

/** The capture format and block size are fixed for one encoder stream. */
internal data class CaptureFormat(val pcm: PcmFormat, val blockSamples: Int)
