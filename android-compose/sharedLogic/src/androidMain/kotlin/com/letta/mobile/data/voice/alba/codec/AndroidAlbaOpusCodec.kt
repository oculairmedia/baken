package com.letta.mobile.data.voice.alba.codec

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Android MediaCodec-backed mono Opus codec, available on API 29 and later.
 * Provisional: encoder headers and timing, decoder buffering and end-of-stream behavior have not
 * been verified against the Alba server on a device.
 */
object AndroidAlbaOpusCodec : AlbaOpusCodec {
    override fun newDecoder(sampleRateHz: Int): AlbaOpusDecoder {
        requireSupported(sampleRateHz)
        return AndroidDecoder(sampleRateHz)
    }

    override fun newEncoder(sampleRateHz: Int, frameMs: Int): AlbaOpusEncoder {
        requireSupported(sampleRateHz)
        require(frameMs == 80) { "Only 80 ms input blocks are supported" }
        return AndroidEncoder(sampleRateHz)
    }

    private fun requireSupported(rate: Int) {
        check(Build.VERSION.SDK_INT >= 29) { "Opus requires Android API 29" }
        require(rate == 24000) { "Alba uses 24 kHz mono PCM" }
    }
}

private const val TIMEOUT_US = 100_000L
private const val PACKET_SAMPLES = 480
private const val BLOCK_SAMPLES = 1920

private fun decoderFormat(rate: Int, header: ByteArray): MediaFormat =
    MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 1).apply {
        setByteBuffer("csd-0", ByteBuffer.wrap(header))
        // Decode all samples: Ogg pre-skip is handled explicitly in the stream reader.
        setByteBuffer("csd-1", nativeLong(0))
        setByteBuffer("csd-2", nativeLong(80_000_000))
    }

private fun nativeLong(value: Long): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply {
    putLong(value)
    flip()
}

private class AndroidDecoder(private val rate: Int) : AlbaOpusDecoder {
    private val ogg = OggOpusReader()
    private var codec: MediaCodec? = null
    private var skip = 0
    private var presentationUs = 0L
    private var closed = false

    override fun decode(bytes: ByteArray): ShortArray {
        check(!closed)
        val output = mutableListOf<Short>()
        for (packet in ogg.append(bytes)) {
            val data = packet.bytes
            if (data.startsWithAscii("OpusHead")) {
                require(codec == null && data.size >= 19 && data[9].toInt() == 1) { "Unsupported Opus header" }
                skip = ((data[10].toInt() and 255) or ((data[11].toInt() and 255) shl 8)) * rate / 48000
                codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).also {
                    it.configure(decoderFormat(rate, data), null, null, 0)
                    it.start()
                }
            } else if (!data.startsWithAscii("OpusTags")) {
                val decoder = checkNotNull(codec) { "OpusHead must precede audio" }
                val index = decoder.dequeueInputBuffer(TIMEOUT_US)
                check(index >= 0) { "Opus decoder input timed out" }
                val buffer = checkNotNull(decoder.getInputBuffer(index))
                buffer.clear()
                buffer.put(data)
                decoder.queueInputBuffer(index, 0, data.size, presentationUs, 0)
                presentationUs += 20_000
                drainPcm(decoder, output)
            }
        }
        return output.toShortArray()
    }

    private fun drainPcm(decoder: MediaCodec, output: MutableList<Short>) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
            if (index < 0) return
            val buffer = checkNotNull(decoder.getOutputBuffer(index)).order(ByteOrder.LITTLE_ENDIAN)
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            while (buffer.remaining() >= 2) {
                val sample = buffer.short
                if (skip > 0) skip-- else output.add(sample)
            }
            decoder.releaseOutputBuffer(index, false)
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            codec?.stop()
            codec?.release()
        }
    }
}

private class AndroidEncoder(private val rate: Int) : AlbaOpusEncoder {
    private val ogg = OggOpusWriter()
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private var timestamp = 0L
    private var granule = 0L
    private var headersWritten = false
    private var closed = false

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 32000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PACKET_SAMPLES * 2)
            setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    override fun encode(pcm: ShortArray): ByteArray {
        check(!closed)
        require(pcm.size == BLOCK_SAMPLES) { "Expected 80 ms of 24 kHz PCM" }
        var result = ByteArray(0)
        for (offset in pcm.indices step PACKET_SAMPLES) {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            check(index >= 0) { "Opus encoder input timed out" }
            val input = checkNotNull(codec.getInputBuffer(index)).order(ByteOrder.LITTLE_ENDIAN)
            input.clear()
            for (i in offset until offset + PACKET_SAMPLES) input.putShort(pcm[i])
            codec.queueInputBuffer(index, 0, PACKET_SAMPLES * 2, timestamp, 0)
            timestamp += 20_000
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outputIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val header = codec.outputFormat.getByteBuffer("csd-0")
                    if (!headersWritten && header != null) {
                        val data = ByteArray(header.remaining())
                        header.get(data)
                        if (data.startsWithAscii("OpusHead")) {
                            headersWritten = true
                            result += ogg.page(data, 0)
                            result += ogg.page(opusTags(), 0)
                        }
                    }
                    continue
                }
                if (outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                if (outputIndex < 0) break
                if (info.size > 0) {
                    val data = ByteArray(info.size)
                    val output = checkNotNull(codec.getOutputBuffer(outputIndex))
                    output.position(info.offset)
                    output.get(data)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        if (!headersWritten && data.startsWithAscii("OpusHead")) {
                            headersWritten = true
                            result += ogg.page(data, 0)
                            result += ogg.page(opusTags(), 0)
                        }
                    } else {
                        check(headersWritten) { "Opus encoder did not provide its identification header" }
                        granule += 960
                        result += ogg.page(data, granule)
                    }
                }
                codec.releaseOutputBuffer(outputIndex, false)
            }
        }
        return result
    }

    override fun close() {
        if (!closed) {
            closed = true
            codec.stop()
            codec.release()
        }
    }
}

private fun ByteArray.startsWithAscii(prefix: String): Boolean =
    size >= prefix.length && prefix.indices.all { this[it] == prefix[it].code.toByte() }

private fun opusTags(): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
    put("OpusTags".toByteArray(Charsets.US_ASCII))
    putInt(0)
    putInt(0)
}.array()
