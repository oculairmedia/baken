package com.letta.mobile.data.voice.alba.live

import com.letta.mobile.data.voice.alba.frame.StreamRange
import com.letta.mobile.data.voice.alba.wire.PlaybackEpoch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The playback ledger: stream-second positions, acks and flush ranges. */
class DuplexPlaybackBufferTest {
    private val rate = 24_000
    private val frame = rate * 8 / 100

    private fun buffer(max: Double = 10.0): DuplexPlaybackBuffer {
        val buffer = DuplexPlaybackBuffer(PlaybackBufferConfig(sampleRateHz = rate, maxBufferedSeconds = max, trimToSeconds = 0.2))
        buffer.setEpoch(PlaybackEpoch(7))
        return buffer
    }

    private fun DuplexPlaybackBuffer.feed(frames: Int, value: Short = 100) = repeat(frames) { append(ShortArray(frame) { value }) }

    private fun DuplexPlaybackBuffer.play(samples: Int): Int = read(ShortArray(samples))

    private fun near(expected: Double, actual: Double) = assertTrue(kotlin.math.abs(expected - actual) < 1e-6, "expected $expected, got $actual")

    @Test
    fun noAckIsSentBeforeTheEpochIsKnown() {
        val unset = DuplexPlaybackBuffer(PlaybackBufferConfig(sampleRateHz = rate))
        unset.append(ShortArray(frame))
        unset.read(ShortArray(frame))
        assertNull(unset.takeAck(force = true))
    }

    @Test
    fun anAckIsDueAboutEveryHundredMillisecondsOfConsumedAudio() {
        val buffer = buffer()
        buffer.feed(10)
        buffer.play(frame)
        assertNull(buffer.takeAck(), "80 ms consumed: not yet due")
        buffer.play(frame)
        val ack = assertNotNull(buffer.takeAck(), "160 ms consumed: due")
        assertEquals(PlaybackEpoch(7), ack.epoch)
        near(0.16, ack.pos)
        near(0.16, ack.played)
        assertTrue(ack.drops.isEmpty())
        near(0.64, ack.buf)
        assertNull(buffer.takeAck(), "nothing new consumed")
    }

    @Test
    fun positionIsStreamSecondsNotWallClock() {
        val buffer = buffer()
        buffer.feed(25)
        near(2.0, buffer.receivedSeconds)
        buffer.play(rate)
        near(1.0, buffer.positionSeconds)
        near(1.0, buffer.bufferedSeconds)
    }

    @Test
    fun anUnderrunReturnsFewerSamplesAndAdvancesNothing() {
        val buffer = buffer()
        buffer.feed(1)
        assertEquals(frame, buffer.play(frame * 2))
        assertEquals(0, buffer.play(frame))
        near(0.08, buffer.positionSeconds)
    }

    @Test
    fun aFlushDropsBufferedAudioAtOnceAndReportsItInTheNextAck() {
        val buffer = buffer()
        buffer.feed(25)
        buffer.play(rate / 2)
        buffer.flush(StreamRange(1.0, 1.4))
        near(0.5, buffer.playedSeconds)
        near(0.5, buffer.positionSeconds)
        buffer.play(rate / 2)
        near(1.0, buffer.playedSeconds)
        val ack = assertNotNull(buffer.takeAck(force = true))
        assertEquals(listOf(StreamRange(1.0, 1.4)), ack.drops)
        near(1.4, ack.pos)
        near(1.0, ack.played)
    }

    @Test
    fun aFlushRangeReachedWhilePlayingIsSkippedNotPlayed() {
        val buffer = buffer()
        buffer.feed(25)
        buffer.flush(StreamRange(0.5, 1.0))
        assertEquals(rate / 2, buffer.play(rate / 2), "first half plays")
        assertEquals(rate / 2, buffer.play(rate / 2), "the flushed range is skipped, the rest plays")
        near(1.5, buffer.positionSeconds)
        near(1.0, buffer.playedSeconds)
        val ack = assertNotNull(buffer.takeAck(force = true))
        assertEquals(listOf(StreamRange(0.5, 1.0)), ack.drops)
    }

    @Test
    fun audioArrivingLaterInsideAFlushedRangeIsDroppedOnArrival() {
        val buffer = buffer()
        buffer.feed(5)
        buffer.flush(StreamRange(0.4, 1.2))
        buffer.feed(10)
        near(1.2, buffer.receivedSeconds)
        buffer.play(rate * 2)
        near(0.4 + (1.2 - 1.2) + 0.0, 0.4)
        val ack = assertNotNull(buffer.takeAck(force = true))
        assertEquals(listOf(StreamRange(0.4, 1.2)), ack.drops)
        near(ack.pos, ack.played + 0.8)
    }

    @Test
    fun anAckAfterAFlushIsDueImmediatelyEvenWithLittleConsumed() {
        val buffer = buffer()
        buffer.feed(5)
        buffer.flush(StreamRange(0.0, 0.16))
        assertTrue(buffer.hasPendingDrops)
        val ack = assertNotNull(buffer.takeAck())
        assertEquals(listOf(StreamRange(0.0, 0.16)), ack.drops)
        near(0.16, ack.pos)
        near(0.0, ack.played)
        assertNull(buffer.takeAck(), "drops are reported once")
    }

    @Test
    fun anOverflowTrimsTheOldestAudioAndCountsItAsDropped() {
        val buffer = buffer(max = 0.5)
        buffer.feed(10)
        assertTrue(buffer.bufferedSeconds <= 0.5)
        val ack = assertNotNull(buffer.takeAck())
        assertTrue(ack.drops.isNotEmpty(), "the trim is reported as a drop")
        near(ack.pos, ack.played + ack.drops.sumOf { it.to - it.from })
    }

    @Test
    fun positionAlwaysEqualsPlayedPlusDropped() {
        val buffer = buffer()
        buffer.feed(30)
        buffer.play(rate / 4)
        buffer.flush(StreamRange(0.5, 0.9))
        buffer.play(rate)
        val ack = assertNotNull(buffer.takeAck(force = true))
        near(ack.pos, ack.played + ack.drops.sumOf { it.to - it.from })
        near(ack.buf, buffer.receivedSeconds - ack.pos)
    }

    @Test
    fun adjacentDropsMergeIntoOneRange() {
        val buffer = buffer()
        buffer.feed(25)
        buffer.flush(StreamRange(0.0, 0.5))
        buffer.flush(StreamRange(0.5, 1.0))
        val ack = assertNotNull(buffer.takeAck(force = true))
        assertEquals(listOf(StreamRange(0.0, 1.0)), ack.drops)
    }

    @Test
    fun aFlushOfAnEmptyOrBackwardsRangeChangesNothing() {
        val buffer = buffer()
        buffer.feed(5)
        buffer.flush(StreamRange(1.0, 1.0))
        buffer.flush(StreamRange(2.0, 1.0))
        assertEquals(false, buffer.hasPendingDrops)
        near(0.4, buffer.bufferedSeconds)
    }

    @Test
    fun clearDropsEverythingBuffered() {
        val buffer = buffer()
        buffer.feed(5)
        buffer.clear()
        near(0.0, buffer.bufferedSeconds)
        val ack = assertNotNull(buffer.takeAck())
        assertEquals(listOf(StreamRange(0.0, 0.4)), ack.drops)
    }

    @Test
    fun loudAudioIsRememberedOnTheStreamTimeline() {
        val buffer = buffer()
        buffer.feed(5, value = 0)
        near(0.0, buffer.loudThroughSeconds)
        buffer.feed(5, value = 20_000)
        near(0.8, buffer.loudThroughSeconds)
    }
}
