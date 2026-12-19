package ca.oculair.baken.util.time

/**
 * The sleeps a periodic collector was frozen through, so time spent asleep counts as one ordinary interval rather
 * than as silence. Whatever runs the collector first after a sleep, a delayed tick or anything else, calls [noteWake]
 * and sees the gap; [shiftPastSleeps] then moves every timestamp taken before each sleep forward by how far that sleep
 * ran past one [intervalMs].
 *
 * Owned by one collector: it is not thread-safe.
 */
internal class SleepGapLedger(private val nowMs: () -> Long, private val intervalMs: Long) {
    /** When the collector last ran. */
    private var lastAwakeMs = nowMs()

    /** Sleeps not yet applied: each is (when the collector last ran before it, how far it slept past one interval). */
    private val sleeps = ArrayList<Pair<Long, Long>>()

    /**
     * The collector runs now. Only it records activity, so everything recorded before a gap predates the sleep,
     * however late the last run before it was.
     */
    fun noteWake() {
        val now = nowMs()
        val slept = now - lastAwakeMs - intervalMs
        if (slept > intervalMs) sleeps += lastAwakeMs to slept
        lastAwakeMs = now
    }

    /** Shifts each timestamp in [seenAtMs] taken before a recorded sleep past it, then forgets those sleeps. */
    fun <K> shiftPastSleeps(seenAtMs: MutableMap<K, Long>) {
        for ((before, gap) in sleeps) seenAtMs.replaceAll { _, seen -> if (seen <= before) seen + gap else seen }
        sleeps.clear()
    }
}
