package com.letta.mobile.data.voice.audio.opus

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OggOpusTest {
    @Test
    fun roundTripsLacingAndFragments() {
        val writer = OggOpusWriter(123)
        val first = ByteArray(510) { it.toByte() }
        val second = byteArrayOf(1, 2, 3)
        val stream = writer.page(first, 0) + writer.page(second, 960)
        val reader = OggOpusReader()
        assertTrue(reader.append(stream.copyOfRange(0, 12)).isEmpty())
        val packets = reader.append(stream.copyOfRange(12, stream.size))
        assertEquals(2, packets.size)
        assertContentEquals(first, packets[0].bytes)
        assertContentEquals(second, packets[1].bytes)
        assertEquals(960, packets[1].granulePosition)
    }

    @Test
    fun rejectsCorruption() {
        val page = OggOpusWriter().page(byteArrayOf(1, 2, 3), 0)
        page[page.lastIndex] = 4
        assertFailsWith<IllegalArgumentException> { OggOpusReader().append(page) }
    }

    @Test
    fun knownOpusHeadCrcFixture() {
        val head = byteArrayOf(79, 112, 117, 115, 72, 101, 97, 100, 1, 1, 56, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
        val page = OggOpusWriter().page(head, 0)
        assertEquals(47, page.size)
        assertContentEquals(byteArrayOf(0x1c.toByte(), 0x9f.toByte(), 0xf5.toByte(), 0xd9.toByte()), page.copyOfRange(22, 26))
        assertContentEquals(head, OggOpusReader().append(page).single().bytes)
    }

    @Test
    fun readsAPacketContinuedAcrossPages() {
        val packet = ByteArray(255 * 255 + 100) { (it % 251).toByte() } // needs more than one page of lacing
        val firstPageSegments = 255
        val second = byteArrayOf(5, 6, 7)
        val firstBody = packet.copyOfRange(0, 255 * firstPageSegments)
        val rest = packet.copyOfRange(firstBody.size, packet.size)
        val stream = handPage(0, -1, ByteArray(firstPageSegments) { 255.toByte() }, firstBody) +
            handPage(1, 480, byteArrayOf(rest.size.toByte(), second.size.toByte()), rest + second)
        // Feed in odd fragments to exercise buffering across the page boundary too.
        val reader = OggOpusReader()
        val packets = mutableListOf<OggPacket>()
        stream.toList().chunked(1000).forEach { packets += reader.append(it.toByteArray()) }
        assertEquals(2, packets.size)
        assertContentEquals(packet, packets[0].bytes)
        assertContentEquals(second, packets[1].bytes)
        assertEquals(480, packets[1].granulePosition)
    }

    @Test
    fun rejectsAContinuationFlagWithoutAPartialPacket() {
        val bad = handPage(1, 0, byteArrayOf(1), byteArrayOf(2))
        val reader = OggOpusReader()
        reader.append(OggOpusWriter().page(byteArrayOf(1), 0))
        assertFailsWith<IllegalArgumentException> { reader.append(bad) }
    }

    @Test
    fun writerMarksEndOfStream() {
        val page = OggOpusWriter().page(byteArrayOf(1, 2), 960, endOfStream = true)
        assertEquals(6, page[5].toInt())
    }

    @Test
    fun rejectsAPacketPastTheMaximumSizeBeforeBufferingIt() {
        // Each page holds 255 full lacing values (65025 bytes) and never ends the packet.
        val pageBytes = 255 * 255
        val body = ByteArray(pageBytes)
        val lacing = ByteArray(255) { 255.toByte() }
        val reader = OggOpusReader()
        assertTrue(MAX_OGG_PACKET_BYTES in pageBytes until 2 * pageBytes)
        assertTrue(reader.append(handPage(0, -1, lacing, body)).isEmpty()) // 65025 <= limit: accepted
        val error = assertFailsWith<IllegalArgumentException> { reader.append(handPage(1, -1, lacing, body)) }
        assertTrue(error.message!!.contains("exceeds"))
    }

    @Test
    fun acceptsAPacketExactlyAtTheMaximumSize() {
        val first = ByteArray(255 * 255)
        val tail = ByteArray(MAX_OGG_PACKET_BYTES - first.size) // 511 bytes: 255 + 255 + 1
        val reader = OggOpusReader()
        reader.append(handPage(0, -1, ByteArray(255) { 255.toByte() }, first))
        val packet = reader.append(handPage(1, 0, byteArrayOf(255.toByte(), 255.toByte(), 1), tail)).single()
        assertEquals(MAX_OGG_PACKET_BYTES, packet.bytes.size)
    }

    @Test
    fun flagsPacketsOnTheEndOfStreamPage() {
        val writer = OggOpusWriter()
        val packets = OggOpusReader().append(writer.page(byteArrayOf(1), 0) + writer.page(byteArrayOf(2), 960, endOfStream = true))
        assertEquals(listOf(false, true), packets.map { it.endOfStream })
    }

    @Test
    fun granuleAndEndFlagBelongOnlyToLastCompletedPacketOnPage() {
        val writer = OggOpusWriter()
        val initial = writer.page(byteArrayOf(1), 0)
        val page = handPage(1, 2960, byteArrayOf(1, 1), byteArrayOf(8, 8)).apply {
            this[5] = 4
            repeat(4) { this[22 + it] = 0 }
            var crc = 0
            for (byte in this) {
                crc = crc xor ((byte.toInt() and 255) shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04c11db7 else crc shl 1 }
            }
            repeat(4) { this[22 + it] = (crc ushr (it * 8)).toByte() }
        }
        val packets = OggOpusReader().append(initial + page).drop(1)
        assertEquals(listOf(-1L, 2960L), packets.map { it.granulePosition })
        assertEquals(listOf(false, true), packets.map { it.endOfStream })
        val decoded = packets.sumOf { opusPacketSamples48k(it.bytes).toLong() }
        val error = assertFailsWith<IllegalArgumentException> { checkInitialOpusGranule(packets.last().granulePosition, decoded) }
        assertTrue(error.message!!.contains("nonzero initial granule"))
    }

    private fun handPage(sequence: Int, granule: Long, lacing: ByteArray, body: ByteArray): ByteArray {
        // Header type: beginning of stream (2) on the first page, continued packet (1) afterwards.
        val page = ByteArray(27 + lacing.size + body.size)
        byteArrayOf(79, 103, 103, 83).copyInto(page)
        page[5] = (if (sequence == 0) 2 else 1).toByte()
        repeat(8) { page[6 + it] = (granule ushr (it * 8)).toByte() }
        repeat(4) { page[14 + it] = (1 ushr (it * 8)).toByte() }
        repeat(4) { page[18 + it] = (sequence ushr (it * 8)).toByte() }
        page[26] = lacing.size.toByte()
        lacing.copyInto(page, 27)
        body.copyInto(page, 27 + lacing.size)
        var crc = 0
        for (byte in page) {
            crc = crc xor ((byte.toInt() and 255) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04c11db7 else crc shl 1 }
        }
        repeat(4) { page[22 + it] = (crc ushr (it * 8)).toByte() }
        return page
    }
}
