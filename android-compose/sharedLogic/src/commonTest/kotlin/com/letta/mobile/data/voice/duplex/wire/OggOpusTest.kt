package com.letta.mobile.data.voice.duplex.wire

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class OggOpusTest {
    private fun packet(size: Int, seed: Int) = ByteArray(size) { ((it * 31 + seed) and 0xFF).toByte() }

    @Test
    fun theCrcMatchesTheOggReferenceValue() {
        // The CRC-32 Ogg uses (MPEG-2 polynomial, no reflection, initial 0) of "123456789".
        assertEquals(0x89A1897F.toInt(), OggCrc.of("123456789".encodeToByteArray()))
    }

    @Test
    fun muxedPacketsComeBackIdenticalWhateverTheChunking() {
        val packets = listOf(packet(3, 1), packet(200, 2), packet(255, 3), packet(600, 4), packet(1, 5))
        val muxer = OggOpusMuxer(serial = 7, inputSampleRate = 24_000)
        val stream = muxer.header() + packets.fold(ByteArray(0)) { all, p -> all + muxer.packet(p, 960) }
        for (chunk in listOf(1, 7, 64, stream.size)) {
            val demuxer = OggOpusDemuxer()
            val out = stream.toList().chunked(chunk).flatMap { demuxer.push(it.toByteArray()) }
            assertEquals(packets.size, out.size, "chunk $chunk")
            packets.zip(out).forEach { (a, b) -> assertContentEquals(a, b) }
            assertEquals(0, demuxer.badPages)
        }
    }

    @Test
    fun aPageWithABadCrcIsDroppedAndTheRestSurvive() {
        val muxer = OggOpusMuxer(serial = 7, inputSampleRate = 24_000)
        val header = muxer.header()
        val first = muxer.packet(packet(20, 1), 960)
        val second = muxer.packet(packet(20, 2), 960)
        val third = muxer.packet(packet(20, 3), 960)
        second[second.size - 1] = (second[second.size - 1] + 1).toByte()
        val demuxer = OggOpusDemuxer()
        val out = demuxer.push(header + first + second + third)
        assertEquals(1, demuxer.badPages)
        assertEquals(2, out.size)
        assertContentEquals(packet(20, 3), out[1])
    }

    @Test
    fun headerPagesCarryOpusHeadAndAValidCrc() {
        val header = OggOpusMuxer(serial = 1, inputSampleRate = 24_000).header()
        assertEquals("OggS", header.copyOfRange(0, 4).decodeToString())
        assertEquals(0x02, header[5].toInt(), "the first page is the beginning of the stream")
        assertEquals("OpusHead", header.copyOfRange(28, 36).decodeToString())
        // Re-demuxing the headers alone yields no audio and no bad pages.
        val demuxer = OggOpusDemuxer()
        assertEquals(0, demuxer.push(header).size)
        assertEquals(0, demuxer.badPages)
    }
}
