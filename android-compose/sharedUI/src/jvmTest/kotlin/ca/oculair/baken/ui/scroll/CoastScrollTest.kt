package ca.oculair.baken.ui.scroll

import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoastScrollTest {
    @Test
    fun productionIsCatchup() {
        assertEquals(CoastConfig(100, 1f, 16_000f, 5f, 240f, 24), CoastConfig())
        val motion = CoastMotion(CoastConfig())
        motion.begin(1200f)
        assertEquals((1200f - 1200f * exp(-5f * 32000000L / 1e9f)) / 5f, motion.advance(32000000))
    }

    @Test
    fun framesAndDistance() {
        for (hz in listOf(60, 120)) {
            checkFrames(hz)
        }
    }

    private fun checkFrames(hz: Int) {
        val config = CoastConfig()
        val motion = CoastMotion(config)
        var position = 0f
        val steps = mutableListOf<Float>()
        var frame = 0
        do {
            val now = ++frame * 1000000000L / hz
            val waiting = now < config.quiet * 1000000L
            val step = if (waiting) 0f else {
                motion.begin(1200f)
                motion.advance(now)
            }
            steps.add(step)
            position += step
            val elapsed = if (waiting) 0 else frame
            assertEquals(240f * (1f - exp(-5f * elapsed / hz)), position, 0.001f)
        } while (waiting || motion.speed > 15f)
        val peak = steps.indexOf(steps.max())
        assertTrue(steps[peak] > steps[peak + 1])
        assertTrue(steps[peak] > steps.getOrElse(peak - 1) { 0f })
        assertEquals(237f, position, 0.3f)
    }

    @Test
    fun restSlowAndResumption() {
        val config = CoastConfig()
        val wheel = WheelBurst(config)
        repeat(6) {
            wheel.record(it * 10L, 0.6f, false)
            wheel.measure(12f)
        }
        wheel.record(70, 0.75f, false)
        repeat(12) {
            wheel.record(80L + it * 10, 0.01f, false)
            wheel.measure(0.2f)
        }
        assertEquals(0f, wheel.launchVelocity(1f, false))
    }
}
