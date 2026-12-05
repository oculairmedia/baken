package com.letta.mobile.data.voice.audio.opus

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Android MediaCodec-backed mono Opus codec, available on API 29 and later.
 * Unverified on device: codec drain timing, Opus headers, Ogg granules, decoder buffering and
 * end-of-stream behavior have not been verified against the duplex server. Drain and granule
 * arithmetic lives in `OpusStreamMath.kt`, where it is unit-tested; this file is only the glue.
 */
object AndroidOpusCodec : OpusCodec {
    override fun newDecoder(sampleRateHz: Int): OpusDecoder {
        requireSupported(sampleRateHz)
        return AndroidDecoder(sampleRateHz)
    }

    override fun newEncoder(sampleRateHz: Int, frameMs: Int): OpusEncoder {
        requireSupported(sampleRateHz)
        require(frameMs == 80) { "Only 80 ms input blocks are supported" }
        return AndroidEncoder(sampleRateHz)
    }

    private fun requireSupported(rate: Int) {
        check(Build.VERSION.SDK_INT >= 29) { "Opus requires Android API 29" }
        require(rate == 24000) { "Only 24 kHz mono PCM is supported" }
    }
}

private const val PACKET_SAMPLES = 480
private const val BLOCK_SAMPLES = 1920
private const val PACKET_US = 20_000L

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

/** Configures and starts [codec], releasing it if either step throws. */
private fun MediaCodec.startOrRelease(format: MediaFormat, flags: Int): MediaCodec {
    var started = false
    try {
        configure(format, null, null, flags)
        start()
        started = true
    } finally {
        if (!started) release()
    }
    return this
}

private fun MediaCodec.stopAndRelease() {
    try {
        stop()
    } finally {
        release()
    }
}

private fun MediaCodec.queueInput(index: Int, data: ByteArray, presentationUs: Long, flags: Int) {
    val buffer = checkNotNull(getInputBuffer(index))
    buffer.clear()
    buffer.put(data)
    queueInputBuffer(index, 0, data.size, presentationUs, flags)
}

private fun MediaCodec.takeOutput(index: Int, info: MediaCodec.BufferInfo): ByteArray {
    val data = ByteArray(info.size)
    if (info.size > 0) {
        val output = checkNotNull(getOutputBuffer(index))
        output.position(info.offset)
        output.get(data)
    }
    releaseOutputBuffer(index, false)
    return data
}

private class AndroidDecoder(private val rate: Int) : OpusDecoder {
    private val ogg = OggOpusReader()
    private var codec: MediaCodec? = null
    private var path: DecodedPcmPath? = null
    private var presentationUs = 0L
    private var initialPageSamples = 0L
    private var initialPageChecked = false
    private var finished = false
    private var closed = false

    override fun decode(bytes: ByteArray): ShortArray {
        check(!closed && !finished)
        val output = mutableListOf<ShortArray>()
        var finalGranule: Long? = null
        return decodeOggBatch(ogg.append(bytes), { finalGranule = it }) { packet ->
            val data = packet.bytes
            when {
                data.startsWithAscii("OpusHead") -> openDecoder(data)
                !data.startsWithAscii("OpusTags") -> {
                    checkInitialPage(data, packet.granulePosition)
                    finalGranule?.let { checkNotNull(path).endOfStream(it) }
                    decodePacket(checkNotNull(codec) { "OpusHead must precede audio" }, data, output)
                }
            }
            output.fold(ShortArray(0)) { all, chunk -> all + chunk }.also { output.clear() }
        }
    }

    private fun checkInitialPage(data: ByteArray, granule: Long) {
        if (initialPageChecked) return
        initialPageSamples += opusPacketSamples48k(data)
        if (granule >= 0) {
            checkInitialOpusGranule(granule, initialPageSamples)
            initialPageChecked = true
        }
    }

    /**
     * Ends the stream: queues end-of-stream, waits for the codec to drain and returns the remaining
     * PCM. Must be called before [close], or the tail of the stream is lost.
     */
    override fun finish(): ShortArray {
        check(!closed)
        val decoder = codec
        val pcm = path
        val nothingToFlush = finished || decoder == null || pcm == null
        finished = true
        if (nothingToFlush) return ShortArray(0)
        checkNotNull(decoder)
        checkNotNull(pcm)
        val output = mutableListOf<ShortArray>()
        val index = awaitInputBuffer(decoder::dequeueInputBuffer) { drainPcm(decoder, pcm, output, false) }
        check(index >= 0) { "Opus decoder input timed out" }
        decoder.queueInput(index, ByteArray(0), presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        check(drainPcm(decoder, pcm, output, true)) { "Opus decoder did not reach end of stream" }
        output += pcm.finish()
        return output.fold(ShortArray(0)) { all, chunk -> all + chunk }
    }

    private fun openDecoder(head: ByteArray) {
        require(codec == null) { "Unsupported Opus header" }
        path = DecodedPcmPath(opusPreSkip(head), rate)
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            .startOrRelease(decoderFormat(rate, head), 0)
    }

    private fun decodePacket(decoder: MediaCodec, data: ByteArray, output: MutableList<ShortArray>) {
        val pcm = checkNotNull(path)
        val index = awaitInputBuffer(decoder::dequeueInputBuffer) { drainPcm(decoder, pcm, output, false) }
        check(index >= 0) { "Opus decoder input timed out" }
        decoder.queueInput(index, data, presentationUs, 0)
        presentationUs += PACKET_US
        drainPcm(decoder, pcm, output, false)
    }

    /** Drains decoded PCM through [pcm]; returns whether the end of the stream was reached. */
    private fun drainPcm(decoder: MediaCodec, pcm: DecodedPcmPath, output: MutableList<ShortArray>, waitForEnd: Boolean): Boolean {
        val info = MediaCodec.BufferInfo()
        return drainCodecOutput(object : CodecOutput {
            override fun poll(timeoutUs: Long): Int = decoder.dequeueOutputBuffer(info, timeoutUs)
            override fun onFormatChanged() {
                // The decoder may output 48 kHz whatever rate was requested: pre-skip and resampling follow it.
                val format = decoder.outputFormat
                if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) pcm.onOutputRate(format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            }
            override fun onBuffer(index: Int): Boolean {
                val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                output += pcm.accept(pcmOf(decoder.takeOutput(index, info)))
                return ended
            }
        }, waitForEnd)
    }

    private fun pcmOf(bytes: ByteArray): ShortArray {
        val samples = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return samples
    }

    /** Releases the codec; call [finish] first, as PCM still inside the codec is discarded. */
    override fun close() {
        if (!closed) {
            closed = true
            codec?.stopAndRelease()
        }
    }
}

private class AndroidEncoder(private val rate: Int) : OpusEncoder {
    private val pager = OggOpusPager(OggOpusWriter(), rate)
    private val codec = createEncoder(rate)
    private var timestamp = 0L
    private var finished = false
    private var closed = false

    override fun encode(pcm: ShortArray): ByteArray {
        check(!closed && !finished)
        require(pcm.size == BLOCK_SAMPLES) { "Expected 80 ms of 24 kHz PCM" }
        val result = ByteArrayOutputStream()
        for (offset in pcm.indices step PACKET_SAMPLES) {
            queuePacket(pcm, offset, result)
            drain(false, result)
        }
        return result.toByteArray()
    }

    private fun queuePacket(pcm: ShortArray, offset: Int, result: ByteArrayOutputStream) {
        val index = awaitInputBuffer(codec::dequeueInputBuffer) { drain(false, result) }
        check(index >= 0) { "Opus encoder input timed out" }
        val data = ByteBuffer.allocate(PACKET_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in offset until offset + PACKET_SAMPLES) data.putShort(pcm[i])
        codec.queueInput(index, data.array(), timestamp, 0)
        timestamp += PACKET_US
        pager.inputConsumed(PACKET_SAMPLES)
    }

    override fun finish(): ByteArray {
        check(!closed)
        if (finished) return ByteArray(0)
        finished = true
        val result = ByteArrayOutputStream()
        val index = awaitInputBuffer(codec::dequeueInputBuffer) { drain(false, result) }
        check(index >= 0) { "Opus encoder input timed out" }
        codec.queueInput(index, ByteArray(0), timestamp, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        check(drain(true, result)) { "Opus encoder did not reach end of stream; the stream would be truncated" }
        result.write(pager.finish())
        return result.toByteArray()
    }

    /** Drains encoder output into [result]; returns whether the end of the stream was reached. */
    private fun drain(waitForEnd: Boolean, result: ByteArrayOutputStream): Boolean {
        val info = MediaCodec.BufferInfo()
        return drainCodecOutput(object : CodecOutput {
            override fun poll(timeoutUs: Long): Int = codec.dequeueOutputBuffer(info, timeoutUs)
            override fun onFormatChanged() {
                codec.outputFormat.getByteBuffer("csd-0")?.let { result.write(headersFrom(it)) }
            }
            override fun onBuffer(index: Int): Boolean = consume(index, info, result)
        }, waitForEnd)
    }

    /** Handles one output buffer; true when it ends the stream. */
    private fun consume(index: Int, info: MediaCodec.BufferInfo, result: ByteArrayOutputStream): Boolean {
        val flags = info.flags
        val data = codec.takeOutput(index, info)
        if (data.isNotEmpty()) result.write(pageFor(data, flags))
        return flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
    }

    /** Assumes MediaCodec's default one access unit per output buffer; multi-frame output is not enabled. */
    private fun pageFor(data: ByteArray, flags: Int): ByteArray =
        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) headers(data) else pager.packet(data)

    private fun headersFrom(header: ByteBuffer): ByteArray = headers(ByteArray(header.remaining()).also { header.get(it) })

    private fun headers(data: ByteArray): ByteArray = pager.headers(opusIdentificationHeader(data), opusTags())

    override fun close() {
        if (!closed) {
            closed = true
            codec.stopAndRelease()
        }
    }
}

private fun createEncoder(rate: Int): MediaCodec {
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 1).apply {
        setInteger(MediaFormat.KEY_BIT_RATE, 32000)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PACKET_SAMPLES * 2)
        setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
    }
    return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).startOrRelease(format, MediaCodec.CONFIGURE_FLAG_ENCODE)
}

private fun ByteArray.startsWithAscii(prefix: String): Boolean =
    size >= prefix.length && prefix.indices.all { this[it] == prefix[it].code.toByte() }

private fun opusTags(): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
    put("OpusTags".toByteArray(Charsets.US_ASCII))
    putInt(0)
    putInt(0)
}.array()
