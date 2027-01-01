package ca.oculair.baken.data.voice.vad

import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.SamplePosition
import kotlin.time.Duration.Companion.milliseconds

/** One detector-sized run of mono samples and where it ends in the capture. */
internal class Hop(val samples: ShortArray, val end: SamplePosition)

/**
 * Re-blocks frames of any size into hops of [size] samples. A gap in sample positions (frames the
 * source dropped) discards the partial hop, so every hop is contiguous audio.
 */
internal class HopSplitter(private val size: DetectorHop) {
    private val pending = ShortArray(size.samples)
    private var filled = 0
    private var expected: Long? = null

    fun split(frame: AudioFrame): List<Hop> {
        if (expected != frame.start.value) filled = 0
        val hops = mutableListOf<Hop>()
        var position = frame.start.value
        frame.samples.forEach { sample ->
            pending[filled++] = sample
            position++
            if (filled == size.samples) {
                hops += Hop(pending.copyOf(), SamplePosition(position))
                filled = 0
            }
        }
        expected = position
        return hops
    }

    fun wipe() {
        pending.fill(0)
        filled = 0
    }
}

/**
 * Keeps a pre-roll ring of the most recent audio and, while a turn is recorded, the turn itself
 * (pre-roll first). Bounded: a turn holds at most [limit] samples; further audio is ignored (the
 * hard cap ends the turn long before). Memory only; [wipe] zeroes everything.
 */
internal class CaptureRecorder(preRoll: Long, private val limit: Long) {
    private val ring = ShortArray(preRoll.toInt())
    private var ringWritten = 0L
    private var historyStart = 0L
    private var guarded = false
    private var prefix = 0L
    private var turn = ShortArray(0)
    private var turnLength = 0

    /** Starts a turn with the current pre-roll. */
    fun begin() {
        discard()
        val kept = minOf(ringWritten - historyStart, ring.size.toLong()).toInt()
        turn = ShortArray(INITIAL_CAPACITY.coerceAtLeast(kept))
        turnLength = 0
        prefix = kept.toLong()
        val oldest = ringWritten - kept
        for (index in 0 until kept) append(ring[((oldest + index) % ring.size).toInt()])
    }

    /** Adds [samples] to the turn, if one is being recorded. */
    fun record(samples: ShortArray) {
        samples.forEach { append(it) }
    }

    /** Separate guarded history from room audio without disturbing an in-progress candidate. */
    fun guard(active: Boolean) {
        if (guarded != active) historyStart = ringWritten
        guarded = active
    }

    /** The ending hop was already delivered; never seed the next turn with it. */
    fun remember(signal: TurnSignal, hop: Hop, guardedLimit: Long) {
        if (signal !is TurnSignal.Ended) remember(hop.samples, guardedLimit)
    }

    /** Keep only [guardedLimit] samples during playback, for a possible interruption. */
    fun remember(samples: ShortArray, guardedLimit: Long = Long.MAX_VALUE) {
        if (ring.isEmpty()) return
        samples.forEach { sample ->
            ring[(ringWritten % ring.size).toInt()] = sample
            ringWritten++
        }
        if (guarded) historyStart = maxOf(historyStart, ringWritten - guardedLimit)
    }

    /** Speaker checks may use only [history] samples before the candidate, even across a guard transition. */
    fun speakerSamples(history: Long): Long = turnLength - prefix + minOf(prefix, history)

    /** A copy of the last [max] samples of the turn so far (all of it when shorter); the caller wipes it. */
    fun tail(max: Long): ShortArray {
        val start = (turnLength - max).coerceAtLeast(0).toInt()
        return turn.copyOfRange(start, turnLength)
    }

    /** The finished turn; the recorder forgets it (the caller owns and later wipes the copy). */
    fun finish(): ShortArray {
        val result = turn.copyOf(turnLength)
        wipe()
        return result
    }

    /** Drops the turn being recorded, zeroing it. */
    fun discard() {
        turn.fill(0)
        turn = ShortArray(0)
        turnLength = 0
        prefix = 0L
    }

    /** Zeroes the turn and the pre-roll. */
    fun wipe() {
        discard()
        ring.fill(0)
        ringWritten = 0
        historyStart = 0L
        guarded = false
    }

    private fun append(sample: Short) {
        if (turnLength >= limit) return
        if (turnLength == turn.size) grow()
        turn[turnLength++] = sample
    }

    private fun grow() {
        val bigger = turn.copyOf(minOf(limit, maxOf(turn.size * 2L, INITIAL_CAPACITY.toLong())).toInt())
        turn.fill(0)
        turn = bigger
    }

    companion object {
        /** Retain only the onset of an interruption while output or its tail is active. */
        val GUARDED_HISTORY = 160.milliseconds

        private const val INITIAL_CAPACITY = 16_000
    }
}
