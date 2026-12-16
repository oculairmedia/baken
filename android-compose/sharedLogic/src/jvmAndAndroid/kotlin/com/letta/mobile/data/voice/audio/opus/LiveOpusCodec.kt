package com.letta.mobile.data.voice.audio.opus

import eu.buney.kopus.OpusDecoder as NativeDecoder
import eu.buney.kopus.OpusEncoder as NativeEncoder
import eu.buney.kopus.getLookahead
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val RATE = 24_000
private const val BLOCK_MS = 80
private const val BLOCK = 1_920
private const val PACKET = 480
private const val GRANULE_SCALE = 2
private const val HEAD_SIZE = 19
private const val MAX_PACKET_BYTES = 4_000
private const val MAX_DECODE_SAMPLES = 2_880

/** Stateful mono live-call streams, backed by the same libopus on desktop and Android. */
object LiveOpusCodec : OpusCodec {
    override fun newEncoder(sampleRateHz: Int, frameMs: Int): OpusEncoder {
        require(sampleRateHz == RATE && frameMs == BLOCK_MS)
        return LiveEncoder()
    }

    override fun newDecoder(sampleRateHz: Int): OpusDecoder {
        require(sampleRateHz == RATE)
        return LiveDecoder()
    }
}

private class LiveEncoder : OpusEncoder {
    private val codec = NativeEncoder(RATE)
    private val packet = ByteArray(MAX_PACKET_BYTES)
    private val pager = OggOpusPager(OggOpusWriter(), RATE)
    private var finished = false

    override fun encode(pcm: ShortArray): ByteArray {
        check(!finished)
        require(pcm.size == BLOCK)
        val output = ByteArrayOutputStream()
        if (!pager.hasHeaders) output.write(headers())
        pager.inputConsumed(pcm.size)
        for (offset in pcm.indices step PACKET) {
            output.write(page(pcm, offset))
        }
        return output.toByteArray()
    }

    private fun page(pcm: ShortArray, offset: Int): ByteArray {
        val size = codec.encode(pcm, offset, PACKET, packet, 0, packet.size)
        check(size in 1..packet.size) { "Opus encoding failed: $size" }
        return pager.packet(packet.copyOf(size))
    }

    private fun headers(): ByteArray {
        val head = ByteBuffer.allocate(HEAD_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".encodeToByteArray()).put(1).put(1)
            .putShort((codec.getLookahead() * GRANULE_SCALE).toShort()).putInt(RATE).putShort(0).put(0)
        return pager.headers(head.array(), "OpusTags".encodeToByteArray() + ByteArray(Long.SIZE_BYTES))
    }

    override fun finish(): ByteArray {
        if (finished) return ByteArray(0)
        finished = true
        if (!pager.hasHeaders) return ByteArray(0)
        // Drain encoder delay, without counting padding as microphone input in the final granule.
        val output = ByteArrayOutputStream()
        for (offset in 0 until codec.getLookahead() step PACKET) {
            output.write(page(ShortArray(PACKET), 0))
        }
        output.write(pager.finish())
        return output.toByteArray()
    }

    override fun close() {
        finished = true
        codec.close()
    }
}

private class LiveDecoder : OpusDecoder {
    private val codec = NativeDecoder(RATE)
    private val buffer = ShortArray(MAX_DECODE_SAMPLES)
    private val reader = OggOpusReader()
    private var path: DecodedPcmPath? = null
    private var firstPageSamples = 0L
    private var checked = false
    private var finished = false

    override fun decode(bytes: ByteArray): ShortArray {
        check(!finished)
        var end: Long? = null
        return decodeOggBatch(reader.append(bytes), { end = it }) { packet ->
            when {
                packet.bytes.hasAsciiPrefix("OpusHead") -> {
                    require(path == null) { "Duplicate OpusHead" }
                    path = DecodedPcmPath(opusPreSkip(packet.bytes), RATE)
                    ShortArray(0)
                }
                packet.bytes.hasAsciiPrefix("OpusTags") -> ShortArray(0)
                else -> audio(packet, end)
            }
        }
    }

    private fun audio(packet: OggPacket, end: Long?): ShortArray {
        val pcm = checkNotNull(path) { "OpusHead must precede audio" }
        if (!checked) {
            firstPageSamples += opusPacketSamples48k(packet.bytes)
            if (packet.granulePosition >= 0) {
                checkInitialOpusGranule(packet.granulePosition, firstPageSamples)
                checked = true
            }
        }
        end?.let(pcm::endOfStream)
        val count = codec.decode(packet.bytes, 0, packet.bytes.size, buffer, 0, buffer.size)
        check(count in 1..buffer.size) { "Opus decoding failed: $count" }
        return pcm.accept(buffer.copyOf(count))
    }

    override fun finish(): ShortArray {
        finished = true
        return path?.finish() ?: ShortArray(0)
    }

    override fun close() {
        finished = true
        codec.close()
    }
}
