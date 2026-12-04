package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.duplex.wire.DuplexEvent
import com.letta.mobile.data.voice.duplex.wire.DuplexTurn
import com.letta.mobile.data.voice.duplex.wire.PlaybackAck
import com.letta.mobile.data.voice.duplex.wire.PlaybackEpoch
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The playback ledger on a 1 kHz stream, so a sample is a millisecond and the numbers read plainly,
 * with a fake device whose playback head the test moves.
 */
class PlaybackLedgerTest {
    private val epoch = PlaybackEpoch(7)

    private fun ledger(maxBuffer: Int = 10_000) = PlaybackLedger(
        PlaybackLedgerConfig(
            sampleRate = 1_000,
            prebuffer = 80.milliseconds,
            maxBuffer = maxBuffer.milliseconds,
            overflowTarget = 200.milliseconds,
            ackEvery = 100.milliseconds,
        ),
    )

    /** A device: what was written, and a head the test advances (never past what was written). */
    private class Device(val ledger: PlaybackLedger) {
        var written = 0L
        var head = 0L

        fun pull(max: Int = 1_000) {
            while (true) written += (ledger.nextOutput(max) ?: return).size
        }

        fun play(frames: Long) {
            head = minOf(written, head + frames)
            ledger.observeHead(head)
        }

        fun discard() {
            ledger.deviceDiscarded(head)
            written = 0
            head = 0
        }
    }

    private fun near(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 1e-9, "expected $expected, was $actual")

    private fun PlaybackLedger.forced(): PlaybackAck = assertNotNull(ack(force = true))

    @Test
    fun nothingIsAcknowledgedBeforeTheEpoch() {
        val ledger = ledger()
        val device = Device(ledger)
        ledger.receive(ShortArray(500))
        device.pull()
        device.play(300)
        assertNull(ledger.ack(force = true), "no epoch yet: no acknowledgment, even forced")
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        val ack = ledger.forced()
        assertEquals(epoch, ack.epoch)
        near(0.3, ack.playedSeconds)
    }

    @Test
    fun playedIsWhatTheDeviceHeadReportsNotWhatWasWrittenOrReceived() {
        val ledger = ledger()
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        val device = Device(ledger)
        ledger.receive(ShortArray(1_000))
        device.pull()
        assertEquals(1_000L, device.written)
        device.play(250)
        val ack = ledger.forced()
        near(0.25, ack.playedSeconds)
        near(0.25, ack.positionSeconds)
        near(0.75, ack.bufferedSeconds)
        assertEquals(emptyList(), ack.dropsSeconds)
    }

    @Test
    fun acknowledgmentsComeEveryHundredMillisecondsOfConsumedAudio() {
        val ledger = ledger()
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        val device = Device(ledger)
        ledger.receive(ShortArray(1_000))
        device.pull()
        device.play(60)
        assertNull(ledger.ack(), "60 ms consumed: not due")
        device.play(40)
        near(0.1, assertNotNull(ledger.ack(), "100 ms consumed: due").positionSeconds)
        device.play(99)
        assertNull(ledger.ack())
        device.play(1)
        near(0.2, assertNotNull(ledger.ack()).positionSeconds)
    }

    @Test
    fun aFlushDiscardsExactlyItsRangeAndIsReportedAsDroppedAtOnce() {
        val ledger = ledger()
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        val device = Device(ledger)
        ledger.receive(ShortArray(1_000) { it.toShort() })
        // Nothing handed to the device yet: the whole range is still buffered here.
        val ack = assertNotNull(ledger.flush(DuplexEvent.Flush(epoch, DuplexTurn(1), 0.2, 0.5)))
        assertEquals(listOf(0.2 to 0.5), ack.dropsSeconds)
        val out = mutableListOf<Short>()
        while (true) out += (ledger.nextOutput(1_000) ?: break).toList()
        assertEquals((0 until 200).map(Int::toShort) + (500 until 1_000).map(Int::toShort), out, "exactly [0.2, 0.5) is gone")
        device.written = out.size.toLong()
        device.play(700)
        val after = ledger.forced()
        near(1.0, after.positionSeconds)
        near(0.7, after.playedSeconds)
        assertEquals(emptyList(), after.dropsSeconds, "drops are reported once")
    }

    @Test
    fun aFlushReachingIntoTheDeviceDiscardsItsUnplayedAudio() {
        val ledger = ledger()
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        val device = Device(ledger)
        ledger.receive(ShortArray(1_000))
        device.pull()
        device.play(300)
        ledger.flush(DuplexEvent.Flush(epoch, DuplexTurn(1), 0.3, 1.0))
        assertTrue(ledger.takeDiscardRequest(), "the pump is told to discard the device's unplayed audio")
        assertTrue(!ledger.takeDiscardRequest(), "once")
        device.discard()
        val ack = ledger.forced()
        assertEquals(listOf(0.3 to 1.0), ack.dropsSeconds)
        near(0.3, ack.playedSeconds)
        near(1.0, ack.positionSeconds)
        near(0.0, ack.bufferedSeconds)
    }

    @Test
    fun audioStillOnItsWayIsDroppedWhenItArrives() {
        val ledger = ledger()
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        ledger.receive(ShortArray(100))
        ledger.flush(DuplexEvent.Flush(epoch, DuplexTurn(1), 0.15, 0.3))
        ledger.forced()
        ledger.receive(ShortArray(300) { (100 + it).toShort() })
        assertEquals(listOf(0.15 to 0.3), ledger.forced().dropsSeconds)
        val out = mutableListOf<Short>()
        while (true) out += (ledger.nextOutput(1_000) ?: break).toList()
        assertEquals(250, out.size)
        assertEquals(149.toShort(), out[149])
        assertEquals(300.toShort(), out[150])
    }

    @Test
    fun aFlushOfAnotherEpochIsIgnored() {
        val ledger = ledger()
        ledger.receive(ShortArray(500))
        assertNull(ledger.flush(DuplexEvent.Flush(epoch, null, 0.0, 0.5)), "before the epoch")
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        assertNull(ledger.flush(DuplexEvent.Flush(PlaybackEpoch(6), null, 0.0, 0.5)), "a stale epoch")
        var total = 0
        while (true) total += (ledger.nextOutput(1_000) ?: break).size
        assertEquals(500, total, "nothing was discarded")
    }

    @Test
    fun overflowDropsTheOldestAndIsReportedImmediately() {
        val ledger = ledger(maxBuffer = 1_000)
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        ledger.receive(ShortArray(1_200))
        val ack = assertNotNull(ledger.ack(), "a drop makes an acknowledgment due at once")
        assertEquals(listOf(0.0 to 1.0), ack.dropsSeconds)
        near(1.0, ack.positionSeconds)
        near(0.0, ack.playedSeconds)
    }

    @Test
    fun playbackWaitsForThePrebuffer() {
        val ledger = ledger()
        ledger.receive(ShortArray(50))
        assertNull(ledger.nextOutput(1_000))
        ledger.receive(ShortArray(40))
        assertEquals(90, ledger.nextOutput(1_000)?.size)
    }

    @Test
    fun playedNeverExceedsWhatWasWritten() {
        val ledger = ledger()
        ledger.onPlayback(DuplexEvent.Playback(epoch, 0.08))
        ledger.receive(ShortArray(200))
        ledger.nextOutput(1_000)
        ledger.observeHead(5_000)
        near(0.2, ledger.forced().playedSeconds)
    }
}
