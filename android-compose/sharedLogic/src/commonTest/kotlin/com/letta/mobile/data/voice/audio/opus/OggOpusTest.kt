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
}
