package ca.oculair.baken.performance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductionJankStatsMonitorTest {

    @Test
    fun `session sampler rejects zero and negative rates`() {
        assertFalse(JankSessionSampler.shouldSample(0.0, draw = 0.0))
        assertFalse(JankSessionSampler.shouldSample(-1.0, draw = 0.0))
    }

    @Test
    fun `session sampler accepts full rate and threshold draws`() {
        assertTrue(JankSessionSampler.shouldSample(1.0, draw = 0.999))
        assertTrue(JankSessionSampler.shouldSample(0.01, draw = 0.009))
        assertFalse(JankSessionSampler.shouldSample(0.01, draw = 0.01))
    }

    @Test
    fun `only jank over the whole millisecond budget is reported`() {
        assertNull(slowFrameDurationMs(isJank = false, durationNanos = 40_000_000L))
        assertNull(slowFrameDurationMs(isJank = true, durationNanos = 16_999_999L))
        assertEquals(17L, slowFrameDurationMs(isJank = true, durationNanos = 17_000_000L))
    }

    @Test
    fun `every qualifying frame keeps its own duration without a detail cap`() {
        val durations = listOf(24L, 40L, 50L, 24L, 40L, 50L)
        val reported = durations.mapNotNull { slowFrameDurationMs(isJank = true, durationNanos = it * 1_000_000L) }
        assertEquals(durations, reported)
    }
}
