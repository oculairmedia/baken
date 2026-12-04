package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.audio.AudioCapture
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.opus.OpusEncoder
import com.letta.mobile.data.voice.audio.pcm.PcmLevels
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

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

    private companion object {
        const val BYTE_MASK = 0xff
        const val BYTE_BITS = 8
    }
}

/**
 * Captures the microphone in [format], encodes it in blocks of [blockSamples] on [dispatcher] (a
 * codec may block) and hands each non-empty encoded run to [send]; reports each block's loudness to
 * [onLevel]; while [muted] returns true the audio is replaced by silence. Runs until cancelled or the capture fails; a capture that ends is reported by returning.
 */
internal suspend fun streamMicrophone(
    capture: AudioCapture,
    encoder: OpusEncoder,
    format: PcmFormat,
    blockSamples: Int,
    dispatcher: CoroutineDispatcher,
    muted: () -> Boolean,
    onLevel: (Float) -> Unit,
    send: (ByteArray) -> Unit,
) {
    val blocker = PcmBlocker(blockSamples)
    capture.capture(format).collect { chunk ->
        blocker.append(chunk.bytes) { block ->
            // Muted, silence still goes out so the host's input clock keeps running.
            val samples = if (muted()) ShortArray(block.size) else block
            onLevel(if (muted()) 0f else PcmLevels.level(samples).value)
            val encoded = withContext(dispatcher) { encoder.encode(samples) }
            if (encoded.isNotEmpty()) send(encoded)
        }
    }
}
