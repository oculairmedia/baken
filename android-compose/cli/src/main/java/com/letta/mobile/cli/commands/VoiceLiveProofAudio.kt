package com.letta.mobile.cli.commands

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * The audio side of the live-voice proof: recorded clips become the microphone timeline of a call (one libopus encoder per
 * call, fed in real time, one Ogg page per 80 ms like the app's encoder), and a reply's Opus bytes are decoded back to a
 * sample count.
 */
internal object ProofAudio {
    const val RATE = 24_000

    /** Samples in one microphone block: 80 ms, the app's encoder block. */
    const val BLOCK = 1_920
    private const val PROCESS_TIMEOUT_S = 60L

    /** [file] as 24 kHz mono PCM. */
    fun loadClip(file: File): ShortArray {
        require(file.isFile) { "clip not found: ${file.name}" }
        val raw = ffmpeg(listOf("-nostdin", "-i", file.path, "-f", "s16le", "-ac", "1", "-ar", RATE.toString(), "-"), ByteArray(0))
        return raw.toShorts()
    }

    /** [ms] of digital silence. */
    fun silence(ms: Long): ShortArray = ShortArray((ms * RATE / MS_PER_S).toInt())

    private const val MS_PER_S = 1_000

    /** [pcm] cut into [BLOCK]-sample blocks, the last one padded with silence. */
    fun blocks(pcm: ShortArray): List<ShortArray> =
        (0 until pcm.size step BLOCK).map { from -> ShortArray(BLOCK).also { pcm.copyInto(it, 0, from, minOf(from + BLOCK, pcm.size)) } }

    /**
     * How many 24 kHz samples [ogg] (one reply item's Opus bytes) decodes to. It is decoded at 48 kHz, Opus's own rate, so no
     * resampler adds or drops any; 20 ms is 960 samples there and 480 here.
     */
    fun decodedSamples(ogg: ByteArray): Long {
        val raw = ffmpeg(listOf("-f", "ogg", "-i", "-", "-f", "s16le", "-ac", "1", "-ar", "48000", "-"), ogg)
        return raw.size / 2L / 2L
    }

    private fun ByteArray.toShorts(): ShortArray {
        val buffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(size / 2) { buffer.short }
    }

    internal fun ffmpegAvailable(): Boolean = runCatching {
        ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor() == 0
    }.getOrDefault(false)

    private fun ffmpeg(args: List<String>, stdin: ByteArray): ByteArray {
        val process = ProcessBuilder(listOf("ffmpeg", "-v", "error") + args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val writer = Thread {
            try {
                process.outputStream.use { it.write(stdin) }
            } catch (_: java.io.IOException) {
                // ffmpeg stopped reading first: its exit status is judged below
            }
        }.also { it.start() }
        val out = ByteArrayOutputStream()
        process.inputStream.use { it.copyTo(out) }
        writer.join()
        check(process.waitFor(PROCESS_TIMEOUT_S, TimeUnit.SECONDS) && process.exitValue() == 0) { "ffmpeg failed" }
        return out.toByteArray()
    }
}

/** Splits a byte stream into whole Ogg pages as it arrives, however the bytes are cut. */
internal class OggPageSplitter {
    private var buffer = ByteArray(0)

    /** The complete pages [bytes] finished; the rest is kept for the next call. */
    fun feed(bytes: ByteArray): List<ByteArray> {
        buffer += bytes
        val pages = mutableListOf<ByteArray>()
        while (true) {
            val size = nextPageSize() ?: break
            pages += buffer.copyOfRange(0, size)
            buffer = buffer.copyOfRange(size, buffer.size)
        }
        return pages
    }

    private fun nextPageSize(): Int? {
        if (buffer.size < HEADER) return null
        require(buffer[0] == 'O'.code.toByte() && buffer[1] == 'g'.code.toByte() && buffer[2] == 'g'.code.toByte()) { "not an Ogg page" }
        val segments = buffer[SEGMENT_COUNT_AT].toInt() and 0xFF
        if (buffer.size < HEADER + segments) return null
        var payload = 0
        repeat(segments) { payload += buffer[HEADER + it].toInt() and 0xFF }
        return (HEADER + segments + payload).takeIf { buffer.size >= it }
    }

    private companion object {
        const val HEADER = 27
        const val SEGMENT_COUNT_AT = 26
    }
}

/**
 * A libopus encoder run as a child process for one call: PCM blocks go in, whole Ogg pages come out as the encoder finishes
 * them (no buffering beyond one 80 ms page), the first two being the stream's headers.
 */
internal class StreamingOpusEncoder : AutoCloseable {
    private val process = ProcessBuilder(
        "ffmpeg", "-v", "error", "-probesize", "32", "-analyzeduration", "0", "-fflags", "nobuffer",
        "-f", "s16le", "-ar", ProofAudio.RATE.toString(), "-ac", "1", "-i", "pipe:0",
        "-c:a", "libopus", "-application", "voip", "-frame_duration", "20", "-page_duration", "80000",
        "-flush_packets", "1", "-muxdelay", "0", "-muxpreload", "0", "-f", "ogg", "pipe:1",
    ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    private val pages = ConcurrentLinkedQueue<ByteArray>()

    private val reader = Thread {
        try {
            val splitter = OggPageSplitter()
            val chunk = ByteArray(CHUNK)
            while (true) {
                val read = process.inputStream.read(chunk)
                if (read < 0) break
                pages.addAll(splitter.feed(chunk.copyOf(read)))
            }
        } catch (_: java.io.IOException) {
            // the encoder was closed under the reader: whatever it finished is already queued
        }
    }.also { it.isDaemon = true; it.start() }

    /** Feeds one microphone block. */
    fun encode(block: ShortArray) {
        val bytes = ByteBuffer.allocate(block.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b -> block.forEach { b.putShort(it) } }.array()
        process.outputStream.write(bytes)
        process.outputStream.flush()
    }

    /** The pages finished since the last call, in order. */
    fun drain(): List<ByteArray> = generateSequence { pages.poll() }.toList()

    override fun close() {
        runCatching { process.outputStream.close() }
        process.destroy()
        reader.join(JOIN_MS)
    }

    private companion object {
        const val CHUNK = 65_536
        const val JOIN_MS = 2_000L
    }
}
