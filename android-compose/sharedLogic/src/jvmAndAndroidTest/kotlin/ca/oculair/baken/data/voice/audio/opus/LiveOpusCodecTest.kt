package ca.oculair.baken.data.voice.audio.opus

import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LiveOpusCodecTest {
    @Test
    fun nativeRoundTripPreservesDurationAndSignalAcrossSplitPages() {
        val encoder = LiveOpusCodec.newEncoder()
        val decoder = LiveOpusCodec.newDecoder()
        try {
            val tone = ShortArray(1920) { (sin(it * 2 * kotlin.math.PI / 60) * 12000).toInt().toShort() }
            val first = encoder.encode(tone)
            assertTrue(first.isNotEmpty())
            val stream = first + encoder.encode(tone) + encoder.finish()
            val packets = OggOpusReader().append(stream)
            assertTrue(packets.last().endOfStream)
            assertEquals(2L * tone.size * 2 + opusPreSkip(packets.first().bytes), packets.last().granulePosition)
            val samples = stream.asList().chunked(37).flatMap { decoder.decode(it.toByteArray()).asList() } + decoder.finish().asList()
            assertEquals(tone.size * 2, samples.size)
            assertTrue(samples.any { it > 1000 })
            assertTrue(samples.any { it < -1000 })
            assertTrue(encoder.finish().isEmpty())
            assertTrue(decoder.finish().isEmpty())
            assertFailsWith<IllegalStateException> { encoder.encode(tone) }
        } finally {
            decoder.close()
            encoder.close()
        }
    }
}
