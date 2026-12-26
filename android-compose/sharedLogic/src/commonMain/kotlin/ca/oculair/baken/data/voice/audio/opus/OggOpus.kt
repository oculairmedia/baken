package ca.oculair.baken.data.voice.audio.opus

/** A packet reconstructed from an Ogg logical stream. */
internal data class OggPacket(
    /** Packet bytes. */ val bytes: ByteArray,
    /** Page granule position, or -1 if no packet completed on the page. */ val granulePosition: Long,
    /** True when the packet completed on a page flagged end-of-stream, so its granule is the final one. */
    val endOfStream: Boolean = false,
)

/** Largest packet [OggOpusReader] reassembles: 64 KiB, above any real Opus packet (at most ~61 KB). */
internal const val MAX_OGG_PACKET_BYTES = 65_536

/** Incremental, CRC-verifying Ogg reader for a single continuous logical stream. */
internal class OggOpusReader {
    private var input = ByteArray(0)
    private var partial = ByteArray(0)
    private var continued = false
    private var serial: Int? = null
    private var sequence: Int? = null

    /** Appends any stream fragment and returns complete packets in order. */
    fun append(bytes: ByteArray): List<OggPacket> {
        input += bytes
        val packets = mutableListOf<OggPacket>()
        while (input.size >= HEADER_SIZE) {
            require(input[0] == 79.toByte() && input[1] == 103.toByte() &&
                input[2] == 103.toByte() && input[3] == 83.toByte()) { "Invalid Ogg capture pattern" }
            require(input[4] == 0.toByte()) { "Unsupported Ogg version" }
            val segments = input[26].toInt() and 255
            val size = pageSize(segments) ?: break
            readPage(input.copyOfRange(0, size), segments, packets)
            input = input.copyOfRange(size, input.size)
        }
        return packets
    }

    private fun readPage(page: ByteArray, segments: Int, packets: MutableList<OggPacket>) {
        val checksum = readInt(page, 22)
        repeat(4) { page[22 + it] = 0 }
        require(oggCrc(page) == checksum) { "Invalid Ogg CRC" }
        val pageSerial = readInt(page, 14)
        val pageSequence = readInt(page, 18)
        if (serial == null) {
            require(page[5].toInt() and 2 != 0 && pageSequence == 0) { "Missing Ogg beginning of stream" }
            serial = pageSerial
        } else {
            require(serial == pageSerial && pageSequence == sequence!! + 1) { "Discontinuous Ogg stream" }
        }
        sequence = pageSequence
        require((page[5].toInt() and 1 != 0) == continued) { "Invalid Ogg continuation" }
        val granule = readLong(page, 6)
        val last = page[5].toInt() and 4 != 0
        var offset = HEADER_SIZE + segments
        val firstPacket = packets.size
        repeat(segments) { index ->
            val length = page[HEADER_SIZE + index].toInt() and 255
            require(partial.size + length <= MAX_OGG_PACKET_BYTES) { "Ogg packet exceeds $MAX_OGG_PACKET_BYTES bytes" }
            partial += page.copyOfRange(offset, offset + length)
            offset += length
            continued = length == 255
            if (length < 255) {
                packets.add(OggPacket(partial, -1, false))
                partial = ByteArray(0)
            }
        }
        if (packets.size > firstPacket) {
            val index = packets.lastIndex
            packets[index] = packets[index].copy(granulePosition = granule, endOfStream = last)
        }
    }

    private fun pageSize(segments: Int): Int? {
        if (input.size < HEADER_SIZE + segments) return null
        var payloadSize = 0
        repeat(segments) { payloadSize += input[HEADER_SIZE + it].toInt() and 255 }
        val size = HEADER_SIZE + segments + payloadSize
        return size.takeIf { input.size >= it }
    }
}

/** Writes a single logical Ogg stream, one complete packet per page. */
internal class OggOpusWriter(private val serial: Int = 1) {
    private var sequence = 0

    /** Encodes a packet as one Ogg page; [granulePosition] uses 48 kHz Opus units. */
    fun page(packet: ByteArray, granulePosition: Long, endOfStream: Boolean = false): ByteArray {
        val segments = packet.size / 255 + 1
        require(segments <= 255) { "Packet exceeds one Ogg page" }
        val page = ByteArray(HEADER_SIZE + segments + packet.size)
        byteArrayOf(79, 103, 103, 83).copyInto(page)
        page[5] = ((if (sequence == 0) 2 else 0) or (if (endOfStream) 4 else 0)).toByte()
        writeLong(page, 6, granulePosition)
        writeInt(page, 14, serial)
        writeInt(page, 18, sequence++)
        page[26] = segments.toByte()
        repeat(segments) { page[HEADER_SIZE + it] = if (it < segments - 1) 255.toByte() else (packet.size % 255).toByte() }
        packet.copyInto(page, HEADER_SIZE + segments)
        writeInt(page, 22, oggCrc(page))
        return page
    }
}

private const val HEADER_SIZE = 27
private const val CRC_POLYNOMIAL = 0x04c11db7

private fun oggCrc(bytes: ByteArray): Int {
    var crc = 0
    for (byte in bytes) {
        crc = crc xor ((byte.toInt() and 255) shl 24)
        repeat(8) { crc = if (crc < 0) (crc shl 1) xor CRC_POLYNOMIAL else crc shl 1 }
    }
    return crc
}

private fun readInt(bytes: ByteArray, offset: Int): Int {
    var result = 0
    repeat(4) { result = result or ((bytes[offset + it].toInt() and 255) shl (it * 8)) }
    return result
}

private fun readLong(bytes: ByteArray, offset: Int): Long {
    var result = 0L
    repeat(8) { result = result or ((bytes[offset + it].toLong() and 255) shl (it * 8)) }
    return result
}

private fun writeInt(bytes: ByteArray, offset: Int, value: Int) {
    repeat(4) { bytes[offset + it] = (value ushr (it * 8)).toByte() }
}

private fun writeLong(bytes: ByteArray, offset: Int, value: Long) {
    repeat(8) { bytes[offset + it] = (value ushr (it * 8)).toByte() }
}
