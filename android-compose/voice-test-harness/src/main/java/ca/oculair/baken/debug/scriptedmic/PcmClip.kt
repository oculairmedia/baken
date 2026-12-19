package ca.oculair.baken.debug.scriptedmic

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A short mono 16-bit speech clip. Its [toString] reports sizes only. */
class PcmClip(
    /** Samples per second. */
    val sampleRateHz: Int,
    /** The samples. */
    val samples: ShortArray,
) {
    override fun toString(): String = "PcmClip(sampleRateHz=$sampleRateHz, samples=${samples.size})"
}

/** Reads the one WAV shape the bundled clips use: PCM, 16-bit, mono. Anything else is refused. */
object WavPcm {
    private const val RIFF_HEADER_BYTES = 12
    private const val CHUNK_HEADER_BYTES = 8
    private const val FMT_MIN_BYTES = 16
    private const val FORMAT_PCM = 1
    private const val BITS_16 = 16
    private const val SAMPLE_BYTES = 2

    /** Decodes [bytes], or throws [IllegalArgumentException] naming what is wrong (never the audio). */
    fun parse(bytes: ByteArray): PcmClip {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= RIFF_HEADER_BYTES && tag(buffer, 0) == "RIFF" && tag(buffer, CHUNK_HEADER_BYTES) == "WAVE") {
            "not a RIFF/WAVE file"
        }
        var sampleRate = 0
        var at = RIFF_HEADER_BYTES
        while (at + CHUNK_HEADER_BYTES <= bytes.size) {
            val name = tag(buffer, at)
            val size = buffer.getInt(at + 4)
            val body = at + CHUNK_HEADER_BYTES
            require(size >= 0 && body + size <= bytes.size) { "chunk $name runs past the end of the file" }
            if (name == "fmt ") sampleRate = readFormat(buffer, body, size)
            if (name == "data") return decodeData(buffer, body, size, sampleRate)
            at = body + size + (size and 1)
        }
        throw IllegalArgumentException("no data chunk")
    }

    private fun readFormat(buffer: ByteBuffer, body: Int, size: Int): Int {
        require(size >= FMT_MIN_BYTES) { "fmt chunk too short" }
        require(buffer.getShort(body).toInt() == FORMAT_PCM) { "not PCM" }
        require(buffer.getShort(body + 2).toInt() == 1) { "not mono" }
        require(buffer.getShort(body + 14).toInt() == BITS_16) { "not 16-bit" }
        return buffer.getInt(body + 4).also { require(it > 0) { "bad sample rate" } }
    }

    private fun decodeData(buffer: ByteBuffer, body: Int, size: Int, sampleRate: Int): PcmClip {
        require(sampleRate > 0) { "data chunk before fmt chunk" }
        val samples = ShortArray(size / SAMPLE_BYTES) { index -> buffer.getShort(body + index * SAMPLE_BYTES) }
        return PcmClip(sampleRate, samples)
    }

    private fun tag(buffer: ByteBuffer, at: Int): String =
        String(CharArray(4) { index -> buffer.get(at + index).toInt().toChar() })
}
