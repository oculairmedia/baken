package com.letta.mobile.ui.perf

import kotlin.math.ceil

/**
 * One phase's frame pacing, from the gaps between consecutive frames the window's frame clock
 * delivered. A gap is what the user sees: a frame that took long to compose, lay out or draw pushes
 * the next frame back by as much.
 */
internal data class FrameIntervalStats(
    val frames: Int,
    val p50Ms: Double,
    val p95Ms: Double,
    val p99Ms: Double,
    val maxMs: Double,
    /** Gaps longer than [JANK_MS]: at least one 60 Hz frame missed. */
    val jank: Int,
    /** Gaps longer than [FREEZE_MS]: a hitch anyone notices. */
    val freezes: Int,
) {
    /** One report line: `frames <phase> count=… p50=… p95=… p99=… max=… jank=… freeze=…`. */
    fun reportLine(phase: String): String =
        "frames $phase count=$frames p50=${p50Ms.fmt()} p95=${p95Ms.fmt()} p99=${p99Ms.fmt()} " +
            "max=${maxMs.fmt()} jank=$jank freeze=$freezes"

    companion object {
        const val JANK_MS: Double = 33.4
        const val FREEZE_MS: Double = 100.0

        /** Stats over [gapsNanos]; all zeros when no frame was recorded. */
        fun of(gapsNanos: LongArray): FrameIntervalStats {
            if (gapsNanos.isEmpty()) return FrameIntervalStats(0, 0.0, 0.0, 0.0, 0.0, 0, 0)
            val ms = DoubleArray(gapsNanos.size) { gapsNanos[it] / NANOS_PER_MS }.also { it.sort() }
            return FrameIntervalStats(
                frames = ms.size,
                p50Ms = ms.nearestRank(50.0),
                p95Ms = ms.nearestRank(95.0),
                p99Ms = ms.nearestRank(99.0),
                maxMs = ms.last(),
                jank = ms.count { it > JANK_MS },
                freezes = ms.count { it > FREEZE_MS },
            )
        }

        /** Nearest-rank percentile of an ascending array. */
        private fun DoubleArray.nearestRank(percentile: Double): Double =
            this[(ceil(percentile / 100.0 * size).toInt() - 1).coerceIn(0, size - 1)]

        private const val NANOS_PER_MS = 1_000_000.0
    }
}

private fun Double.fmt(): String = "%.2f".format(java.util.Locale.ROOT, this)
