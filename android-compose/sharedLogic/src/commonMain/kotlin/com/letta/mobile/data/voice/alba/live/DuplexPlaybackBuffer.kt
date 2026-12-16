package com.letta.mobile.data.voice.alba.live

import com.letta.mobile.data.voice.alba.frame.PlaybackAck
import com.letta.mobile.data.voice.alba.frame.StreamRange
import com.letta.mobile.data.voice.alba.wire.AlbaWire
import com.letta.mobile.data.voice.alba.wire.PlaybackEpoch
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** How [DuplexPlaybackBuffer] sizes itself and paces acknowledgments. */
data class PlaybackBufferConfig(
    /** Samples per second of the decoded stream; the server's Opus is 24 kHz. */
    val sampleRateHz: Int = AlbaWire.SAMPLE_RATE_HZ,
    /** Above this much buffered audio the oldest is dropped (counted as dropped in the next ack). */
    val maxBufferedSeconds: Double = DEFAULT_MAX_SECONDS,
    /** An overflow drops oldest audio until this much remains. */
    val trimToSeconds: Double = DEFAULT_TRIM_SECONDS,
    /** An ack is due once this much audio was consumed since the previous one. */
    val ackEverySeconds: Double = DEFAULT_ACK_SECONDS,
) {
    init {
        require(sampleRateHz > 0 && trimToSeconds in 0.0..maxBufferedSeconds && ackEverySeconds > 0.0) { "Invalid playback buffer sizes" }
    }

    private companion object {
        const val DEFAULT_MAX_SECONDS = 0.6
        const val DEFAULT_TRIM_SECONDS = 0.2
        const val DEFAULT_ACK_SECONDS = 0.1
    }
}

/**
 * The jitter buffer between the decoded server audio and the speaker, and the playback ledger the
 * server needs: it counts **stream samples**, the decoded server audio from the start of the call
 * (80 ms per frame), never wall-clock time.
 *
 * - [append] adds decoded audio; the speaker thread calls [read] to take samples. Samples read are
 *   *played*; samples skipped by a [flush] or an overflow trim are *dropped*; the position is
 *   played plus dropped, so `pos - played` is exactly the dropped audio.
 * - A flush range `[from, to)` is remembered, so audio that arrives later inside it is dropped too,
 *   and playback skips straight over a range it reaches while reading.
 * - [takeAck] builds the `0x08` acknowledgment: due once about 100 ms were consumed, or at once when
 *   drops are pending (`force` insists). Nothing is acked before [setEpoch].
 *
 * Thread-safe: the decoder side and the speaker thread may call it concurrently.
 */
class DuplexPlaybackBuffer(private val config: PlaybackBufferConfig = PlaybackBufferConfig()) {
    private companion object {
        const val LOUD_LEVEL = 0.02
        const val PCM_FULL_SCALE = 32768.0
    }


    private val lock = SynchronizedObject()
    private val chunks = ArrayDeque<ShortArray>()
    private var offset = 0
    private var buffered = 0L
    private var received = 0L
    private var played = 0L
    private var dropped = 0L
    private var lastAckPosition = 0L
    private val pendingDrops = mutableListOf<LongRange>()
    private val flushes = mutableListOf<LongRange>()
    private var epoch: PlaybackEpoch? = null
    private var loudThrough = 0L

    /** The epoch announced for this call; acks carry it. Null before the playback event. */
    val currentEpoch: PlaybackEpoch? get() = synchronized(lock) { epoch }

    /** Stream seconds of decoded audio received so far. */
    val receivedSeconds: Double get() = synchronized(lock) { seconds(received) }

    /** Stream seconds consumed so far (played plus dropped). */
    val positionSeconds: Double get() = synchronized(lock) { seconds(played + dropped) }

    /** Stream seconds actually played. */
    val playedSeconds: Double get() = synchronized(lock) { seconds(played) }

    /** Seconds of audio waiting to be played. */
    val bufferedSeconds: Double get() = synchronized(lock) { seconds(buffered) }

    /**
     * Stream seconds up to which received audio was audibly loud (above 0.02 of full scale in some append);
     * with [positionSeconds] it tells whether Alba is talking now, without a clock.
     */
    val loudThroughSeconds: Double get() = synchronized(lock) { seconds(loudThrough) }

    /** Whether drops happened since the last ack and one is owed at once. */
    val hasPendingDrops: Boolean get() = synchronized(lock) { pendingDrops.isNotEmpty() }

    /** Announces the call's playback epoch. */
    fun setEpoch(value: PlaybackEpoch) = synchronized(lock) { epoch = value }

    /** Adds decoded audio; applies remembered flushes and trims an overflow. */
    fun append(samples: ShortArray) = synchronized(lock) {
        if (samples.isEmpty()) return@synchronized
        chunks.addLast(samples)
        buffered += samples.size
        received += samples.size
        if (isLoud(samples)) loudThrough = received
        applyFlushes()
        trimOverflow()
    }

    /**
     * Copies up to `out.size` samples into [out] and counts them as played; returns how many. Fewer
     * than asked (or zero) is an underrun: the caller plays silence for the rest.
     */
    fun read(out: ShortArray): Int = synchronized(lock) {
        var filled = 0
        while (filled < out.size) {
            applyFlushes()
            val position = played + dropped
            val limit = flushes.filter { it.first > position }.minOfOrNull { it.first - position } ?: Long.MAX_VALUE
            val take = min(min((out.size - filled).toLong(), buffered), limit).toInt()
            if (take == 0) break
            copy(out, filled, take)
            filled += take
            played += take
        }
        filled
    }

    /** Drops every buffered sample in stream seconds `[range.from, range.to)` now and remembers the range for audio still on its way. */
    fun flush(range: StreamRange) = synchronized(lock) {
        val from = samples(range.from)
        val to = samples(range.to)
        if (to > from) flushes += from until to
        applyFlushes()
    }

    /** Drops everything buffered (a reset); counted as dropped. */
    fun clear() = synchronized(lock) {
        drop(buffered)
        flushes.clear()
    }

    /** The ack that is due now, or null. `force` builds one even if little was consumed (after a flush). */
    fun takeAck(force: Boolean = false): PlaybackAck? = synchronized(lock) {
        val current = epoch ?: return@synchronized null
        val position = played + dropped
        val due = force || pendingDrops.isNotEmpty() || position - lastAckPosition >= samples(config.ackEverySeconds)
        if (!due) return@synchronized null
        lastAckPosition = position
        val drops = pendingDrops.map { StreamRange(seconds(it.first), seconds(it.last + 1)) }
        pendingDrops.clear()
        PlaybackAck(current, seconds(position), seconds(played), drops, seconds(buffered))
    }

    private fun applyFlushes() {
        if (flushes.isEmpty()) return
        var position = played + dropped
        for (range in flushes.toList()) {
            if (position in range && buffered > 0) {
                drop(min(range.last + 1 - position, buffered))
                position = played + dropped
            }
        }
        flushes.removeAll { it.last < position }
    }

    private fun trimOverflow() {
        if (buffered <= samples(config.maxBufferedSeconds)) return
        drop(buffered - samples(config.trimToSeconds))
    }

    /** Skips [count] buffered samples, recording the range as dropped (adjacent ranges merge). */
    private fun drop(count: Long) {
        if (count <= 0) return
        val start = played + dropped
        skip(count)
        dropped += count
        val last = pendingDrops.lastOrNull()
        if (last != null && last.last + 1 == start) pendingDrops[pendingDrops.lastIndex] = last.first until start + count
        else pendingDrops += start until start + count
    }

    private fun skip(count: Long) {
        var left = count
        while (left > 0 && chunks.isNotEmpty()) {
            val first = chunks.first()
            val step = min(left, (first.size - offset).toLong()).toInt()
            offset += step
            left -= step
            buffered -= step
            if (offset == first.size) {
                chunks.removeFirst()
                offset = 0
            }
        }
    }

    private fun copy(out: ShortArray, at: Int, count: Int) {
        var written = 0
        while (written < count) {
            val first = chunks.first()
            val step = min(count - written, first.size - offset)
            first.copyInto(out, at + written, offset, offset + step)
            written += step
            offset += step
            buffered -= step
            if (offset == first.size) {
                chunks.removeFirst()
                offset = 0
            }
        }
    }

    private fun isLoud(samples: ShortArray): Boolean {
        var sum = 0.0
        samples.forEach { sum += it.toDouble() * it.toDouble() }
        return sqrt(sum / samples.size) / PCM_FULL_SCALE > LOUD_LEVEL
    }

    private fun samples(seconds: Double): Long = max(0L, (seconds * config.sampleRateHz).roundToLong())

    private fun seconds(samples: Long): Double = samples.toDouble() / config.sampleRateHz
}
