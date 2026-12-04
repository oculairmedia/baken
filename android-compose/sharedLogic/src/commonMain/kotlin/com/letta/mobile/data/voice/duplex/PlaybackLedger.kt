package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.duplex.wire.DuplexEvent
import com.letta.mobile.data.voice.duplex.wire.PlaybackAck
import com.letta.mobile.data.voice.duplex.wire.PlaybackEpoch
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How a [PlaybackLedger] buffers and acknowledges. */
data class PlaybackLedgerConfig(
    /** The decoded stream's sample rate (the server streams 24 kHz). */
    val sampleRate: Int = DEFAULT_RATE,
    /** Audio gathered before output starts, and again after an underrun. */
    val prebuffer: Duration = 80.milliseconds,
    /** Locally buffered audio beyond this is dropped from the oldest end (and reported as dropped). */
    val maxBuffer: Duration = 1.seconds,
    /** What an overflow keeps. */
    val overflowTarget: Duration = 200.milliseconds,
    /** Consumed audio between two regular acknowledgments. */
    val ackEvery: Duration = 100.milliseconds,
) {
    private companion object {
        const val DEFAULT_RATE = 24_000
    }
}

/**
 * The ledger of one call's server audio, in stream samples counted from the call's start: what
 * arrived, what is buffered here, what was handed to the device, what the device ACTUALLY played
 * (from its playback head, never from bytes written or received) and what was dropped (overflow)
 * or flushed. It produces the `0x08` acknowledgments of the duplex protocol.
 *
 * The device side is driven by one playback pump ([pumpPlayback]): it takes output with
 * [nextOutput], reports the device's played frame count with [observeHead], and performs device
 * discards [takeDiscardRequest] asks for, reporting them with [deviceDiscarded]. The network side
 * calls [receive], [onPlayback] and [flush]; anyone may call [ack]. Thread-safe.
 *
 * Rules: no acknowledgment before the call's epoch is known; a flush of another epoch is ignored;
 * a flush discards unplayed audio in its range at once (buffered here now, written to the device by
 * the pump's next step, and audio still arriving later) and counts it as dropped; regular
 * acknowledgments go out every [PlaybackLedgerConfig.ackEvery] of consumed audio and at once when
 * something was dropped or flushed.
 */
class PlaybackLedger(private val config: PlaybackLedgerConfig = PlaybackLedgerConfig()) {
    private val lock = SynchronizedObject()
    private val rate = config.sampleRate.toLong()
    private var epoch: PlaybackEpoch? = null
    private var received = 0L
    private val local = ArrayDeque<Piece>()
    private val device = ArrayDeque<Segment>()
    private var written = 0L
    private var head = 0L
    private var playedBefore = 0L
    private val flushes = mutableListOf<LongRange>()
    private val drops = mutableListOf<LongArray>()
    private var lastAckPosition = 0L
    private var discardRequested = false
    private var started = false

    /** Stores the call's [epoch] (the `playback` event). */
    fun onPlayback(event: DuplexEvent.Playback) = synchronized(lock) { epoch = event.epoch }

    /** Appends decoded server audio; parts inside a pending flush are dropped on arrival. */
    fun receive(samples: ShortArray) = synchronized(lock) {
        if (samples.isEmpty()) return@synchronized
        val start = received
        received += samples.size
        var cursor = start
        val end = start + samples.size
        for (range in flushes.sortedBy { it.first }) {
            val from = maxOf(range.first, cursor)
            val to = minOf(range.last + 1, end)
            if (to <= from) continue
            keep(samples, start, cursor, from)
            addDrop(from, to)
            cursor = to
        }
        keep(samples, start, cursor, end)
        flushes.removeAll { it.last + 1 <= received }
        trimOverflow()
    }

    /**
     * Honours [event]: drops its range from what is buffered here, asks the pump to discard the
     * device's unplayed audio when the range reaches into it, and keeps the range for audio still
     * on its way. Returns the acknowledgment to send at once, or null for a stale epoch.
     */
    fun flush(event: DuplexEvent.Flush): PlaybackAck? = synchronized(lock) {
        if (epoch == null || event.epoch != epoch) return@synchronized null
        val from = samplesAt(event.fromSeconds)
        val to = samplesAt(event.toSeconds)
        if (to <= from) return@synchronized ackLocked(force = true)
        dropLocal(from, to)
        if (deviceUnplayed().any { (a, b) -> a < to && b > from }) discardRequested = true
        if (to > received) flushes += from until to
        ackLocked(force = true)
    }

    /** Up to [max] samples for the device, or null while there is nothing (or not enough yet) to start with. */
    fun nextOutput(max: Int): ShortArray? = synchronized(lock) {
        val buffered = localBuffered()
        if (buffered == 0L) {
            started = false
            return@synchronized null
        }
        if (!started && buffered < samplesFor(config.prebuffer)) return@synchronized null
        started = true
        val piece = local.first()
        val count = minOf(max, piece.remaining)
        val out = piece.samples.copyOfRange(piece.offset, piece.offset + count)
        device.addLast(Segment(piece.start + piece.offset, count.toLong(), written))
        written += count
        piece.offset += count
        if (piece.remaining == 0) local.removeFirst()
        out
    }

    /** The device reports it has played [played] frames since it was opened or last discarded. */
    fun observeHead(played: Long) = synchronized(lock) {
        head = played.coerceIn(head, written)
        while (device.size > 1 && device.first().deviceEnd <= head) device.removeFirst()
    }

    /** Whether a flush asked for the device's unplayed audio to be discarded; clears the request. */
    fun takeDiscardRequest(): Boolean = synchronized(lock) { discardRequested.also { discardRequested = false } }

    /**
     * The device discarded everything it had not played; it had played [playedBefore] frames until
     * then. What it never played is dropped, and its frame count starts again at 0.
     */
    fun deviceDiscarded(playedBefore: Long) = synchronized(lock) {
        head = playedBefore.coerceIn(head, written)
        deviceUnplayed().forEach { (a, b) -> addDrop(a, b) }
        this.playedBefore += head
        device.clear()
        written = 0
        head = 0
        started = false
    }

    /**
     * The acknowledgment due now: always with [force], else once [PlaybackLedgerConfig.ackEvery] of
     * audio was consumed since the last one or something was dropped. Null before the epoch is known
     * or when none is due.
     */
    fun ack(force: Boolean = false): PlaybackAck? = synchronized(lock) { ackLocked(force) }

    /** Seconds played so far, for tests and diagnostics. */
    val playedSeconds: Double get() = synchronized(lock) { (playedBefore + head).toDouble() / rate }

    private fun ackLocked(force: Boolean): PlaybackAck? {
        val current = epoch ?: return null
        val position = consumed()
        val due = force || drops.isNotEmpty() || position - lastAckPosition >= samplesFor(config.ackEvery)
        if (!due) return null
        lastAckPosition = position
        val reported = drops.map { (a, b) -> seconds(a) to seconds(b) }
        drops.clear()
        val buffered = (written - head) + localBuffered()
        return PlaybackAck(current, seconds(position), seconds(playedBefore + head), reported, seconds(buffered))
    }

    /** The next stream sample to be output: everything before it was played or dropped. */
    private fun consumed(): Long {
        if (head >= written) return local.firstOrNull()?.let { it.start + it.offset } ?: received
        val segment = device.first { head < it.deviceEnd }
        return segment.streamStart + (head - segment.deviceStart).coerceAtLeast(0)
    }

    /** The device's unplayed audio as stream ranges `[from, to)`. */
    private fun deviceUnplayed(): List<LongArray> = device.mapNotNull { segment ->
        val playedOfIt = (head - segment.deviceStart).coerceIn(0, segment.count)
        if (playedOfIt == segment.count) null else longArrayOf(segment.streamStart + playedOfIt, segment.streamStart + segment.count)
    }

    private fun keep(samples: ShortArray, start: Long, from: Long, to: Long) {
        if (to <= from) return
        local.addLast(Piece(from, samples.copyOfRange((from - start).toInt(), (to - start).toInt())))
    }

    private fun dropLocal(from: Long, to: Long) {
        val kept = ArrayDeque<Piece>()
        for (piece in local) {
            val a = piece.start + piece.offset
            val b = piece.start + piece.samples.size
            val cutFrom = maxOf(a, from)
            val cutTo = minOf(b, to)
            if (cutTo <= cutFrom) {
                kept.addLast(piece)
                continue
            }
            if (cutFrom > a) kept.addLast(piece.slice(a, cutFrom))
            addDrop(cutFrom, cutTo)
            if (b > cutTo) kept.addLast(piece.slice(cutTo, b))
        }
        local.clear()
        local.addAll(kept)
    }

    private fun trimOverflow() {
        if (localBuffered() < samplesFor(config.maxBuffer)) return
        var excess = localBuffered() - samplesFor(config.overflowTarget)
        while (excess > 0 && local.isNotEmpty()) {
            val piece = local.first()
            val take = minOf(excess, piece.remaining.toLong()).toInt()
            val from = piece.start + piece.offset
            addDrop(from, from + take)
            piece.offset += take
            excess -= take
            if (piece.remaining == 0) local.removeFirst()
        }
    }

    private fun addDrop(from: Long, to: Long) {
        if (to <= from) return
        val last = drops.lastOrNull()
        if (last != null && last[1] == from) last[1] = to else drops += longArrayOf(from, to)
    }

    private fun localBuffered(): Long = local.sumOf { it.remaining.toLong() }

    private fun samplesFor(duration: Duration): Long = duration.inWholeMicroseconds * rate / MICROS

    private fun samplesAt(seconds: Double): Long = kotlin.math.round(seconds * rate).toLong()

    private fun seconds(samples: Long): Double = samples.toDouble() / rate

    /** Buffered server audio starting at stream sample [start]; [offset] samples already went out. */
    private class Piece(val start: Long, val samples: ShortArray, var offset: Int = 0) {
        val remaining: Int get() = samples.size - offset

        fun slice(from: Long, to: Long): Piece = Piece(from, samples.copyOfRange((from - start).toInt(), (to - start).toInt()))
    }

    /** [count] stream samples from [streamStart], written to the device at its frame [deviceStart]. */
    private class Segment(val streamStart: Long, val count: Long, val deviceStart: Long) {
        val deviceEnd: Long get() = deviceStart + count
    }

    private companion object {
        const val MICROS = 1_000_000L
    }
}
