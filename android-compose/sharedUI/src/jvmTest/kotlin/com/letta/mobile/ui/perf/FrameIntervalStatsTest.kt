package com.letta.mobile.ui.perf

import kotlin.test.Test
import kotlin.test.assertEquals

class FrameIntervalStatsTest {
    private fun gaps(vararg ms: Double) = LongArray(ms.size) { (ms[it] * 1_000_000).toLong() }

    @Test
    fun `no frames reports zeros`() {
        assertEquals(FrameIntervalStats(0, 0.0, 0.0, 0.0, 0.0, 0, 0), FrameIntervalStats.of(LongArray(0)))
    }

    @Test
    fun `percentiles are nearest rank and jank counts missed frames`() {
        // 18 smooth frames, one missed frame and one freeze.
        val stats = FrameIntervalStats.of(gaps(*DoubleArray(18) { 16.0 }, 40.0, 120.0))
        assertEquals(20, stats.frames)
        assertEquals(16.0, stats.p50Ms)
        assertEquals(40.0, stats.p95Ms)
        assertEquals(120.0, stats.p99Ms)
        assertEquals(120.0, stats.maxMs)
        assertEquals(2, stats.jank)
        assertEquals(1, stats.freezes)
    }

    @Test
    fun `report line carries every figure the driver parses`() {
        assertEquals(
            "frames chat-scroll count=2 p50=16.00 p95=33.50 p99=33.50 max=33.50 jank=1 freeze=0",
            FrameIntervalStats.of(gaps(16.0, 33.5)).reportLine("chat-scroll"),
        )
    }

    @Test
    fun `the transcript has unique ids and every row kind`() {
        val messages = PerfTranscript.messages(turns = 8)
        assertEquals(32, messages.size)
        assertEquals(messages.size, messages.map { it.id }.toSet().size)
        assertEquals(true, messages.any { it.isReasoning } && messages.any { !it.toolCalls.isNullOrEmpty() })
    }
}
