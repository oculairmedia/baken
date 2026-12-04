package com.letta.mobile.data.voice.audio.opus

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpusStreamMathTest {
    private fun head(preSkip: Int) = byteArrayOf(
        79, 112, 117, 115, 72, 101, 97, 100, 1, 1, (preSkip and 255).toByte(), (preSkip shr 8).toByte(),
        0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0,
    )

    private val tags = ByteArray(16)

    @Test
    fun preSkipIsReadAndRescaled() {
        assertEquals(3840, opusPreSkip(head(3840)))
        assertEquals(1920, preSkipSamples(3840, 24000))
        assertFailsWith<IllegalArgumentException> { opusPreSkip(ByteArray(5)) }
    }

    @Test
    fun granulesIncludePreSkip() {
        assertEquals(3840L + 960 * 3, granuleAfterPackets(3840, 3))
        // Real input shorter than the packets carry: 100 ms of 24 kHz = 4800 granules.
        assertEquals(3840L + 4800, endGranule(3840, 2400, 24000, 6))
        // Never beyond what the packets carry, never before the previous page.
        assertEquals(granuleAfterPackets(3840, 2), endGranule(3840, 999_999, 24000, 2))
        assertEquals(granuleAfterPackets(3840, 1), endGranule(3840, 0, 24000, 2))
    }

    @Test
    fun preSkipDropsSamplesAcrossChunks() {
        val skip = PreSkip(5)
        assertContentEquals(shortArrayOf(), skip.apply(shortArrayOf(1, 2, 3)))
        assertContentEquals(shortArrayOf(9), skip.apply(shortArrayOf(4, 5, 9)))
        assertContentEquals(shortArrayOf(7, 8), skip.apply(shortArrayOf(7, 8)))
    }

    @Test
    fun pagerHoldsLastPacketAndEndsWithFlaggedPageAfterPreSkip() {
        val pager = OggOpusPager(OggOpusWriter(7), 24000)
        val reader = OggOpusReader()
        val packets = mutableListOf<OggPacket>()
        var stream = pager.headers(head(3840), tags)
        assertContentEquals(ByteArray(0), pager.headers(head(3840), tags))
        repeat(3) { stream += pager.packet(byteArrayOf(it.toByte(), 1)) }
        pager.inputConsumed(1200) // 50 ms of real 24 kHz input = 2400 granules at 48 kHz
        stream += pager.finish()
        assertContentEquals(ByteArray(0), pager.finish())
        packets += reader.append(stream)
        assertEquals(5, packets.size)
        // Headers, then each page counts the pre-skip; the last is trimmed to the real input length.
        assertEquals(listOf(0L, 0L, 3840L + 960, 3840L + 1920, 3840L + 2400), packets.map { it.granulePosition })
        // The last page carries the end-of-stream flag (bit 4 of the header type); earlier ones do not.
        val flags = pageFlags(stream)
        assertEquals(listOf(false, false, false, false, true), flags)
    }

    @Test
    fun pagerWithoutPacketsOrHeadersEmitsNothing() {
        val pager = OggOpusPager(OggOpusWriter(), 24000)
        assertFalse(pager.hasHeaders)
        assertContentEquals(ByteArray(0), pager.finish())
        assertFailsWith<IllegalStateException> { OggOpusPager(OggOpusWriter(), 24000).packet(byteArrayOf(1)) }
    }

    private class ScriptedOutput(
        private val poll: (Long) -> Int,
        private val endsStream: Boolean = false,
    ) : CodecOutput {
        val consumed = mutableListOf<Int>()
        var formats = 0
        override fun poll(timeoutUs: Long): Int = poll.invoke(timeoutUs)
        override fun onFormatChanged() { formats++ }
        override fun onBuffer(index: Int): Boolean { consumed += index; return endsStream }
    }

    @Test
    fun drainPollsWithoutBlockingUntilNothingIsReady() {
        val script = ArrayDeque(listOf(CodecSignal.FORMAT_CHANGED, 4, CodecSignal.BUFFERS_CHANGED, 5, CodecSignal.TRY_AGAIN_LATER, 6))
        val timeouts = mutableListOf<Long>()
        val output = ScriptedOutput({ timeouts += it; script.removeFirst() })
        assertFalse(drainCodecOutput(output, waitForEnd = false))
        assertEquals(listOf(4, 5), output.consumed)
        assertEquals(1, output.formats)
        assertTrue(timeouts.all { it == 0L })
        assertEquals(1, script.size)
    }

    @Test
    fun drainWaitsOnlyBoundedlyForTheEndOfStream() {
        val script = ArrayDeque(listOf(CodecSignal.TRY_AGAIN_LATER, CodecSignal.TRY_AGAIN_LATER, 9))
        val timeouts = mutableListOf<Long>()
        assertTrue(drainCodecOutput(ScriptedOutput({ timeouts += it; script.removeFirst() }, endsStream = true), true))
        assertEquals(listOf(0L, WAIT_US, WAIT_US), timeouts)
        val never = mutableListOf<Long>()
        assertFalse(drainCodecOutput(ScriptedOutput({ never += it; CodecSignal.TRY_AGAIN_LATER }), true))
        assertEquals(listOf(0L) + List(END_IDLE_POLLS) { WAIT_US }, never)
    }

    @Test
    fun drainStopsOnAnUnknownNegativeStatus() {
        assertFalse(drainCodecOutput(ScriptedOutput({ -99 }), waitForEnd = true))
    }

    @Test
    fun inputBufferIsTakenImmediatelyAndWaitsOnlyWhenNoneIsFree() {
        var drains = 0
        val timeouts = mutableListOf<Long>()
        assertEquals(2, awaitInputBuffer(3, 100_000, { timeouts += it; 2 }, { drains++ }))
        assertEquals(listOf(0L), timeouts)
        assertEquals(0, drains)
        val results = ArrayDeque(listOf(-1, -1, 1))
        timeouts.clear()
        assertEquals(1, awaitInputBuffer(3, 100_000, { timeouts += it; results.removeFirst() }, { drains++ }))
        assertEquals(listOf(0L, 100_000L, 100_000L), timeouts)
        assertEquals(2, drains)
        assertEquals(-1, awaitInputBuffer(2, 1, { -1 }, {}))
    }

    private fun pageFlags(stream: ByteArray): List<Boolean> {
        val flags = mutableListOf<Boolean>()
        var offset = 0
        while (offset < stream.size) {
            flags += stream[offset + 5].toInt() and 4 != 0
            val segments = stream[offset + 26].toInt() and 255
            var payload = 0
            repeat(segments) { payload += stream[offset + 27 + it].toInt() and 255 }
            offset += 27 + segments + payload
        }
        return flags
    }
}
