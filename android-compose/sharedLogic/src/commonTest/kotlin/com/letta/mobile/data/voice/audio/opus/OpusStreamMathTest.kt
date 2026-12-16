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
    fun maximumPreSkipDoesNotOverflow() {
        assertEquals(65535, preSkipSamples(65535, 48000))
    }

    @Test
    fun codecSpecificDataExtractsRawAndUnifiedOpusHeaders() {
        val header = head(312)
        val unified = "AOPUSHDR".encodeToByteArray() + byteArrayOf(19, 0, 0, 0, 0, 0, 0, 0) + header
        assertContentEquals(header, opusIdentificationHeader(header))
        assertContentEquals(header, opusIdentificationHeader(unified))
        assertFailsWith<IllegalArgumentException> { opusIdentificationHeader(unified.copyOf(20)) }
        assertFailsWith<IllegalArgumentException> { opusIdentificationHeader(ByteArray(19)) }
    }

    @Test
    fun packetDurationFollowsTocAndFrameCount() {
        assertEquals(480, opusPacketSamples48k(byteArrayOf(0)))
        assertEquals(960, opusPacketSamples48k(byteArrayOf(8)))
        assertEquals(1920, opusPacketSamples48k(byteArrayOf(9)))
        assertEquals(2880, opusPacketSamples48k(byteArrayOf(11, 3)))
        assertFailsWith<IllegalArgumentException> { opusPacketSamples48k(byteArrayOf(11, 0)) }
    }

    @Test
    fun granulesCountDecodedSamplesWithoutAddingPreSkip() {
        // RFC 7845 section 4: a non-final granule is the 48 kHz samples decoded so far, pre-skip included.
        assertEquals(960L * 3, granuleAfterPackets(3))
        // Real input shorter than the packets carry: pre-skip 3840 + 100 ms of 24 kHz (4800 granules).
        assertEquals(3840L + 4800, endGranule(3840, 2400, 24000, 10))
        // Never beyond what the packets carry, never before the previous page.
        assertEquals(granuleAfterPackets(2), endGranule(3840, 999_999, 24000, 2))
        assertEquals(granuleAfterPackets(1), endGranule(312, 0, 24000, 2))
    }

    @Test
    fun aConformingDecoderKeepsExactlyTheInputLength() {
        // Pre-skip 312, 80 ms of 24 kHz input (1920 samples = 3840 at 48 kHz), five 20 ms packets.
        val preSkip = 312
        val final = endGranule(preSkip, 1920, 24000, 5)
        assertEquals(312L + 3840, final)
        // Decoder arithmetic: total decoded = 5 * 960 = 4800; drop the pre-skip at the start and trim
        // the end padding to the final granule.
        val decoded = 5 * 960L
        val kept = minOf(decoded, final) - preSkip
        assertEquals(3840L, kept)
        assertEquals(3840L, retainedSamples48k(final, preSkip))
        assertEquals(1920L, retainedSamples(final, preSkip, 24000))
    }

    @Test
    fun retainedSamplesNeverGoNegative() {
        assertEquals(0L, retainedSamples48k(100, 312))
        assertEquals(0L, retainedSamples(0, 312, 24000))
    }

    @Test
    fun decodedPathAppliesPreSkipAtTheActualRateAndResamplesToTheRequestedRate() {
        // Requested 24 kHz, codec outputs 48 kHz: pre-skip 312 @48k is dropped before resampling.
        val path = DecodedPcmPath(preSkip48k = 312, requestedRate = 24000)
        path.onOutputRate(48000)
        val raw = ShortArray(312 + 4800) { if (it < 312) 7000 else 0 }
        val out = path.accept(raw) + path.finish()
        // 4800 kept 48 kHz samples -> 2400 at 24 kHz, and the pre-skip junk (7000) did not leak in.
        assertEquals(2400, out.size)
        assertTrue(out.all { it.toInt() == 0 })
    }

    @Test
    fun decodedPathUsesTheDirectPathWhenRatesMatch() {
        val path = DecodedPcmPath(preSkip48k = 960, requestedRate = 24000) // 480 samples at 24 kHz
        path.onOutputRate(24000)
        val first = path.accept(ShortArray(400) { 1 })
        val second = path.accept(ShortArray(200) { (it + 10).toShort() })
        assertEquals(0, first.size)
        assertContentEquals(ShortArray(120) { (it + 90).toShort() }, second)
        assertEquals(0, path.finish().size)
    }

    @Test
    fun decodedPathAssumesTheRequestedRateWhenTheCodecNeverReportsOne() {
        val path = DecodedPcmPath(preSkip48k = 96, requestedRate = 24000)
        assertEquals(10, path.accept(ShortArray(58)).size)
    }

    @Test
    fun decodedPathTrimsEndPaddingToTheFinalGranule() {
        // Pre-skip 312, 3840 real 48 kHz samples; the codec emits 5 * 960 = 4800 samples at 48 kHz.
        val path = DecodedPcmPath(preSkip48k = 312, requestedRate = 48000)
        path.onOutputRate(48000)
        path.endOfStream(endGranule(312, 1920, 24000, 5))
        val chunks = List(5) { path.accept(ShortArray(960) { 1 }) }
        assertEquals(3840, chunks.sumOf { it.size } + path.finish().size)
    }

    @Test
    fun decodedPathWithoutEndPaddingIsUntouched() {
        val path = DecodedPcmPath(preSkip48k = 312, requestedRate = 48000)
        path.onOutputRate(48000)
        path.endOfStream(312L + 4800) // final granule equals everything decoded
        assertEquals(4800, path.accept(ShortArray(5112)).size)
    }

    @Test
    fun decodedPathRejectsAChangingRateAndUseAfterFinish() {
        val path = DecodedPcmPath(0, 24000)
        path.onOutputRate(48000)
        path.onOutputRate(48000)
        assertFailsWith<IllegalStateException> { path.onOutputRate(24000) }
        assertFailsWith<IllegalArgumentException> { DecodedPcmPath(0, 24000).onOutputRate(0) }
        path.finish()
        assertFailsWith<IllegalStateException> { path.accept(ShortArray(1)) }
    }

    @Test
    fun preSkipDropsSamplesAcrossChunks() {
        val skip = PreSkip(5)
        assertContentEquals(shortArrayOf(), skip.apply(shortArrayOf(1, 2, 3)))
        assertContentEquals(shortArrayOf(9), skip.apply(shortArrayOf(4, 5, 9)))
        assertContentEquals(shortArrayOf(7, 8), skip.apply(shortArrayOf(7, 8)))
    }

    @Test
    fun pagerHoldsLastPacketAndEndsWithFlaggedPageTrimmedToInput() {
        val pager = OggOpusPager(OggOpusWriter(7), 24000)
        val reader = OggOpusReader()
        val packets = mutableListOf<OggPacket>()
        var stream = pager.headers(head(312), tags)
        assertContentEquals(ByteArray(0), pager.headers(head(312), tags))
        repeat(5) { stream += pager.packet(byteArrayOf(8, 1)) }
        pager.inputConsumed(1920) // 80 ms of real 24 kHz input = 3840 granules at 48 kHz
        stream += pager.finish()
        assertContentEquals(ByteArray(0), pager.finish())
        packets += reader.append(stream)
        assertEquals(7, packets.size)
        // Headers, then plain packet counts; the last is preSkip + real input length (RFC 7845 section 4).
        val granules = packets.map { it.granulePosition }
        assertEquals(listOf(0L, 0L, 960L, 1920L, 2880L, 3840L, 312L + 3840), granules)
        // A conforming decoder drops the pre-skip and keeps exactly the 3840 input samples.
        assertEquals(3840L, granules.last() - 312)
        assertEquals(listOf(false, false, false, false, false, false, true), packets.map { it.endOfStream })
        // The last page carries the end-of-stream flag (bit 4 of the header type); earlier ones do not.
        val flags = pageFlags(stream)
        assertEquals(listOf(false, false, false, false, false, false, true), flags)
    }

    @Test
    fun pagerTracksVariablePacketDurations() {
        val pager = OggOpusPager(OggOpusWriter(), 24000)
        val stream = pager.headers(head(0), tags) +
            pager.packet(byteArrayOf(0)) + pager.packet(byteArrayOf(8)) +
            pager.packet(byteArrayOf(9)) + run { pager.inputConsumed(1680); pager.finish() }
        assertEquals(listOf(0L, 0L, 480L, 1440L, 3360L), OggOpusReader().append(stream).map { it.granulePosition })
    }

    @Test
    fun pagerTrimsTheFinalVariableDurationPacket() {
        val pager = OggOpusPager(OggOpusWriter(), 24000)
        val stream = pager.headers(head(0), tags) + pager.packet(byteArrayOf(0)) + pager.packet(byteArrayOf(8)) +
            run { pager.inputConsumed(500); pager.finish() }
        assertEquals(listOf(0L, 0L, 480L, 1000L), OggOpusReader().append(stream).map { it.granulePosition })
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
        assertEquals(2, awaitInputBuffer({ timeouts += it; 2 }, { drains++ }))
        assertEquals(listOf(0L), timeouts)
        assertEquals(0, drains)
        val results = ArrayDeque(listOf(-1, -1, 1))
        timeouts.clear()
        assertEquals(1, awaitInputBuffer({ timeouts += it; results.removeFirst() }, { drains++ }))
        assertEquals(listOf(0L, 100_000L, 100_000L), timeouts)
        assertEquals(2, drains)
        assertEquals(-1, awaitInputBuffer({ -1 }, {}))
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
