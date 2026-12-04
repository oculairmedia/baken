package com.letta.mobile.data.voice.audio.android

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.pcm.StreamingResampler
import com.letta.mobile.data.voice.audio.pcm.VoiceAudioException
import com.letta.mobile.data.voice.duplex.DuplexAudioPort
import com.letta.mobile.data.voice.duplex.DuplexSpeakerPort
import com.letta.mobile.data.voice.duplex.OpusDecoderPort
import com.letta.mobile.data.voice.duplex.OpusEncoderPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Alba duplex audio on Android: MediaCodec `audio/opus` (the encoder needs Android 10, API 29, so
 * [create] returns null below it and voice mode uses the cascade) and a streaming `AudioTrack` with
 * voice-communication usage, the output the communication microphone's echo canceller is paired
 * with, so Alba's own voice is not heard back as the person speaking.
 */
object AndroidDuplexAudio {
    /** The port, or null where the device cannot encode Opus. */
    fun create(): DuplexAudioPort? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Port else null

    private object Port : DuplexAudioPort {
        override fun opusEncoder(sampleRate: Int): OpusEncoderPort = MediaCodecOpusEncoder(sampleRate)

        override fun opusDecoder(sampleRate: Int): OpusDecoderPort = MediaCodecOpusDecoder(sampleRate)

        override fun speaker(sampleRate: Int): DuplexSpeakerPort = TrackSpeaker(sampleRate)
    }
}

private const val MIME_OPUS = "audio/opus"
private const val BYTES_PER_SAMPLE = 2
private const val NO_WAIT = 0L
private const val MICROS_PER_SECOND = 1_000_000L
private const val OPUS_RATE = 48_000

/** Drains every ready output buffer of [codec] into [sink], skipping codec-config buffers. */
private fun drain(codec: MediaCodec, sink: (ByteBuffer, Int) -> Unit) {
    val info = MediaCodec.BufferInfo()
    while (true) {
        val index = codec.dequeueOutputBuffer(info, NO_WAIT)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
        if (index < 0) return
        val buffer = codec.getOutputBuffer(index)
        if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            sink(buffer, info.size)
        }
        codec.releaseOutputBuffer(index, false)
    }
}

/** Queues [bytes] into [codec]; false when no input buffer was free. */
private fun queue(codec: MediaCodec, bytes: ByteArray, presentationUs: Long): Boolean {
    val index = codec.dequeueInputBuffer(INPUT_WAIT_US)
    if (index < 0) return false
    val buffer = codec.getInputBuffer(index) ?: return false
    buffer.clear()
    buffer.put(bytes)
    codec.queueInputBuffer(index, 0, bytes.size, presentationUs, 0)
    return true
}

private const val INPUT_WAIT_US = 5_000L

private class MediaCodecOpusEncoder(private val sampleRate: Int) : OpusEncoderPort {
    private val codec = runCatching {
        MediaCodec.createEncoderByType(MIME_OPUS).apply {
            val format = MediaFormat.createAudioFormat(MIME_OPUS, sampleRate, 1)
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }.getOrElse { throw VoiceAudioException(VoiceErrorCode.UNAVAILABLE) }
    private var samples = 0L

    override fun encode(pcm: ShortArray): List<ByteArray> {
        val bytes = ByteBuffer.allocate(pcm.size * BYTES_PER_SAMPLE).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(pcm)
        queue(codec, bytes.array(), samples * MICROS_PER_SECOND / sampleRate)
        samples += pcm.size
        val packets = mutableListOf<ByteArray>()
        drain(codec) { buffer, size -> packets += ByteArray(size).also(buffer::get) }
        return packets
    }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
    }

    private companion object {
        const val BIT_RATE = 32_000
    }
}

private class MediaCodecOpusDecoder(private val sampleRate: Int) : OpusDecoderPort {
    private val codec = runCatching {
        MediaCodec.createDecoderByType(MIME_OPUS).apply {
            val format = MediaFormat.createAudioFormat(MIME_OPUS, OPUS_RATE, 1)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
            format.setByteBuffer("csd-1", nanos(0))
            format.setByteBuffer("csd-2", nanos(SEEK_PREROLL_NS))
            configure(format, null, null, 0)
            start()
        }
    }.getOrElse { throw VoiceAudioException(VoiceErrorCode.UNAVAILABLE) }
    private var packets = 0L
    private var resampler: StreamingResampler? = null
    private var resamplerRate = 0

    override fun decode(packet: ByteArray): ShortArray {
        queue(codec, packet, packets++ * PACKET_US)
        val out = mutableListOf<ShortArray>()
        drain(codec) { buffer, size ->
            val pcm = ShortArray(size / BYTES_PER_SAMPLE)
            buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
            out += toRate(pcm)
        }
        return if (out.size == 1) out[0] else ShortArray(out.sumOf { it.size }).also { all ->
            var at = 0
            out.forEach { it.copyInto(all, at); at += it.size }
        }
    }

    /** The codec's output rate (read from its format) brought to [sampleRate]. */
    private fun toRate(pcm: ShortArray): ShortArray {
        val rate = runCatching { codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(OPUS_RATE)
        if (rate == sampleRate) return pcm
        if (resampler == null || resamplerRate != rate) {
            resampler = StreamingResampler(PcmFormat(rate), PcmFormat(sampleRate))
            resamplerRate = rate
        }
        return checkNotNull(resampler).process(pcm)
    }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
    }

    private companion object {
        const val SEEK_PREROLL_NS = 80_000_000L
        const val PACKET_US = 80_000L
        const val HEAD_SIZE = 19
        const val RATE_AT = 12

        fun opusHead(): ByteArray = ByteArray(HEAD_SIZE).also { head ->
            "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head)
            head[8] = 1
            head[9] = 1
            ByteBuffer.wrap(head, RATE_AT, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(OPUS_RATE)
        }

        fun nanos(value: Long): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).also { it.flip() }
    }
}

/** An `AudioTrack` whose played-frame count restarts at 0 after every [discard]. */
private class TrackSpeaker(sampleRate: Int) : DuplexSpeakerPort {
    private val track: AudioTrack
    private var base = 0L

    init {
        val mask = AudioFormat.CHANNEL_OUT_MONO
        val minimum = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) throw VoiceAudioException(VoiceErrorCode.UNSUPPORTED_FORMAT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minimum * 2)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw VoiceAudioException(VoiceErrorCode.UNAVAILABLE)
        }
        track.play()
    }

    override suspend fun write(samples: ShortArray) {
        withContext(Dispatchers.IO) { track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) }
    }

    override fun playedFrames(): Long = head() - base

    override fun discard(): Long {
        val played = playedFrames()
        runCatching {
            track.pause()
            track.flush()
            track.play()
        }
        base = head()
        return played
    }

    private fun head(): Long = track.playbackHeadPosition.toLong() and UNSIGNED_INT

    override fun close() {
        runCatching {
            track.pause()
            track.flush()
            track.stop()
        }
        track.release()
    }

    private companion object {
        const val UNSIGNED_INT = 0xFFFFFFFFL
    }
}
