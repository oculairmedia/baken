package ca.oculair.baken.performance

import org.junit.Assert.assertFalse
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
}
