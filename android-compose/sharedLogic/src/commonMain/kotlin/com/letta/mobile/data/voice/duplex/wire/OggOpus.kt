package com.letta.mobile.data.voice.duplex.wire

/**
 * Ogg page framing (RFC 3533) for one logical Opus stream (RFC 7845): the CRC-32 Ogg uses
 * (polynomial 0x04C11DB7, no reflection, initial 0), a muxer that wraps Opus packets in pages, and
 * a streaming demuxer that turns arbitrary byte runs back into packets, checking every page's CRC.
 * Pure Kotlin; no platform codec involved.
 */
object OggCrc {
    private const val POLY = 0x04C11DB7
    private const val HIGH_BIT = 0x80000000.toInt()
    private val table = IntArray(TABLE_SIZE) { index ->
        var crc = index shl SHIFT_TOP
        repeat(BITS) { crc = if (crc and HIGH_BIT != 0) (crc shl 1) xor POLY else crc shl 1 }
        crc
    }

    /** The CRC of [bytes] in `[from, to)`. */
    fun of(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Int {
        var crc = 0
        for (i in from until to) {
            crc = (crc shl BITS) xor table[((crc ushr SHIFT_TOP) xor (bytes[i].toInt() and BYTE)) and BYTE]
        }
        return crc
    }

    private const val TABLE_SIZE = 256
    private const val SHIFT_TOP = 24
    private const val BITS = 8
    private const val BYTE = 0xFF
}

/** Layout constants of an Ogg page header. */
internal object OggLayout {
    const val HEADER = 27
    const val FLAG_CONTINUED = 0x01
    const val FLAG_FIRST = 0x02
    const val FLAG_LAST = 0x04
    const val CRC_AT = 22
    const val SEGMENTS_AT = 26
    const val GRANULE_AT = 6
    const val SERIAL_AT = 14
    const val SEQUENCE_AT = 18
    const val MAX_SEGMENT = 255
    const val MAX_SEGMENTS = 255
    val CAPTURE = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte())
}

/**
 * Writes one Opus stream as Ogg pages: [header] gives the two header pages (OpusHead, OpusTags);
 * each [packet] gives one page holding that packet, with its granule position advanced by the
 * packet's 48 kHz sample count. Pages carry a valid CRC. Not thread-safe.
 */
class OggOpusMuxer(
    private val serial: Int,
    private val inputSampleRate: Int,
    private val channels: Int = 1,
    private val preSkip: Int = DEFAULT_PRE_SKIP,
) {
    private var sequence = 0
    private var granule = 0L

    /** The OpusHead and OpusTags pages that start the stream. */
    fun header(): ByteArray {
        val head = ByteArray(OPUS_HEAD_SIZE).also { b ->
            "OpusHead".encodeToByteArray().copyInto(b)
            b[VERSION_AT] = 1
            b[CHANNELS_AT] = channels.toByte()
            putLe(b, PRE_SKIP_AT, preSkip.toLong(), 2)
            putLe(b, RATE_AT, inputSampleRate.toLong(), 4)
        }
        val vendor = "baken".encodeToByteArray()
        val tags = ByteArray(OPUS_TAGS_FIXED + vendor.size).also { b ->
            "OpusTags".encodeToByteArray().copyInto(b)
            putLe(b, TAGS_VENDOR_LEN_AT, vendor.size.toLong(), 4)
            vendor.copyInto(b, TAGS_VENDOR_AT)
        }
        return page(head, OggLayout.FLAG_FIRST, 0) + page(tags, 0, 0)
    }

    /** One page holding [packet], which covers [samples48k] samples at 48 kHz. */
    fun packet(packet: ByteArray, samples48k: Int, last: Boolean = false): ByteArray {
        granule += samples48k
        return page(packet, if (last) OggLayout.FLAG_LAST else 0, granule)
    }

    private fun page(packet: ByteArray, flags: Int, granulePosition: Long): ByteArray {
        val lacing = lacingOf(packet.size)
        val out = ByteArray(OggLayout.HEADER + lacing.size + packet.size)
        OggLayout.CAPTURE.copyInto(out)
        out[5] = flags.toByte()
        putLe(out, OggLayout.GRANULE_AT, granulePosition, 8)
        putLe(out, OggLayout.SERIAL_AT, serial.toLong(), 4)
        putLe(out, OggLayout.SEQUENCE_AT, (sequence++).toLong(), 4)
        out[OggLayout.SEGMENTS_AT] = lacing.size.toByte()
        lacing.copyInto(out, OggLayout.HEADER)
        packet.copyInto(out, OggLayout.HEADER + lacing.size)
        putLe(out, OggLayout.CRC_AT, OggCrc.of(out).toLong() and UINT, 4)
        return out
    }

    private fun lacingOf(size: Int): ByteArray {
        val full = size / OggLayout.MAX_SEGMENT
        require(full < OggLayout.MAX_SEGMENTS) { "Opus packet too large for one page" }
        return ByteArray(full + 1) { i -> if (i < full) OggLayout.MAX_SEGMENT.toByte() else (size % OggLayout.MAX_SEGMENT).toByte() }
    }

    private companion object {
        const val DEFAULT_PRE_SKIP = 312
        const val OPUS_HEAD_SIZE = 19
        const val VERSION_AT = 8
        const val CHANNELS_AT = 9
        const val PRE_SKIP_AT = 10
        const val RATE_AT = 12
        const val OPUS_TAGS_FIXED = 20
        const val TAGS_VENDOR_LEN_AT = 8
        const val TAGS_VENDOR_AT = 12
        const val UINT = 0xFFFFFFFFL
    }
}

/**
 * Reassembles Ogg pages from byte runs of any size and yields the Opus audio packets in order,
 * skipping the OpusHead/OpusTags headers. A page whose CRC does not match is dropped and counted
 * in [badPages] (along with any packet continuing across it). Not thread-safe.
 */
class OggOpusDemuxer {
    private var buffer = ByteArray(0)
    private var partial: ByteArray? = null
    private var headersLeft = OPUS_HEADER_PACKETS

    /** Pages dropped for a bad CRC. */
    var badPages: Int = 0
        private set

    /** Feeds [bytes] and returns every audio packet completed by them. */
    fun push(bytes: ByteArray): List<ByteArray> {
        buffer += bytes
        val packets = mutableListOf<ByteArray>()
        while (true) {
            val start = findCapture()
            if (start < 0) {
                buffer = buffer.copyOfRange(maxOf(0, buffer.size - (OggLayout.CAPTURE.size - 1)), buffer.size)
                break
            }
            if (start > 0) buffer = buffer.copyOfRange(start, buffer.size)
            val length = pageLength() ?: break
            if (buffer.size < length) break
            val page = buffer.copyOfRange(0, length)
            buffer = buffer.copyOfRange(length, buffer.size)
            readPage(page, packets)
        }
        return packets
    }

    private fun findCapture(): Int {
        val c = OggLayout.CAPTURE
        for (i in 0..buffer.size - c.size) {
            if (buffer[i] == c[0] && buffer[i + 1] == c[1] && buffer[i + 2] == c[2] && buffer[i + 3] == c[3]) return i
        }
        return -1
    }

    private fun pageLength(): Int? {
        if (buffer.size < OggLayout.HEADER) return null
        val segments = buffer[OggLayout.SEGMENTS_AT].toInt() and BYTE
        if (buffer.size < OggLayout.HEADER + segments) return null
        var body = 0
        for (i in 0 until segments) body += buffer[OggLayout.HEADER + i].toInt() and BYTE
        return OggLayout.HEADER + segments + body
    }

    private fun readPage(page: ByteArray, packets: MutableList<ByteArray>) {
        val stored = getLe(page, OggLayout.CRC_AT, 4).toInt()
        val check = page.copyOf().also { it.fill(0, OggLayout.CRC_AT, OggLayout.CRC_AT + 4) }
        if (OggCrc.of(check) != stored) {
            badPages++
            partial = null
            return
        }
        val continued = page[5].toInt() and OggLayout.FLAG_CONTINUED != 0
        if (!continued) partial = null
        val segments = page[OggLayout.SEGMENTS_AT].toInt() and BYTE
        var offset = OggLayout.HEADER + segments
        var current = if (continued) partial ?: ByteArray(0) else ByteArray(0)
        for (i in 0 until segments) {
            val size = page[OggLayout.HEADER + i].toInt() and BYTE
            current += page.copyOfRange(offset, offset + size)
            offset += size
            if (size < OggLayout.MAX_SEGMENT) {
                emit(current, packets)
                current = ByteArray(0)
            }
        }
        partial = current.takeIf { it.isNotEmpty() }
    }

    private fun emit(packet: ByteArray, packets: MutableList<ByteArray>) {
        if (headersLeft > 0 && (packet.startsWith(OPUS_HEAD) || packet.startsWith(OPUS_TAGS))) {
            headersLeft--
            return
        }
        if (packet.isNotEmpty()) packets += packet
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private companion object {
        const val OPUS_HEADER_PACKETS = 2
        const val BYTE = 0xFF
        val OPUS_HEAD = "OpusHead".encodeToByteArray()
        val OPUS_TAGS = "OpusTags".encodeToByteArray()
    }
}

private const val BYTE_BITS = 8
private const val BYTE_MASK = 0xFFL

private fun putLe(bytes: ByteArray, at: Int, value: Long, width: Int) {
    for (i in 0 until width) bytes[at + i] = ((value ushr (BYTE_BITS * i)) and BYTE_MASK).toByte()
}

private fun getLe(bytes: ByteArray, at: Int, width: Int): Long {
    var value = 0L
    for (i in 0 until width) value = value or ((bytes[at + i].toLong() and BYTE_MASK) shl (BYTE_BITS * i))
    return value
}
