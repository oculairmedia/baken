package ca.oculair.baken.ui.scroll

import kotlin.math.abs
import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoastScrollTest {
    @Test
    fun productionIsCatchup() {
        assertEquals(CoastConfig(100, 1f, 6000f, 5f, 240f, 24, CoastStart.Catchup), CoastConfig())
        val motion = CoastMotion(CoastConfig())
        assertEquals(0f, motion.waitFrame(16000000, 1200f))
        motion.begin(1200f)
        assertEquals((1200f - 1200f * exp(-5f * 32000000L / 1e9f)) / 5f, motion.advance(32000000))
    }

    @Test
    fun framesAndDistance() {
        for (hz in listOf(60, 120)) for (start in CoastStart.entries) {
            val config = CoastConfig(start = start)
            val motion = CoastMotion(config)
            var position = 0f
            val steps = mutableListOf<Float>()
            var frame = 0
            do {
                val now = ++frame * 1000000000L / hz
                val waiting = now < config.quiet * 1000000L
                val step = if (waiting) motion.waitFrame(now, 1200f) else {
                    motion.begin(1200f)
                    motion.advance(now)
                }
                steps.add(step)
                position += step
                val elapsed = when (start) {
                    CoastStart.Catchup -> if (waiting) 0 else frame
                    CoastStart.Smooth -> (frame - if (hz == 60) 1 else 2).coerceAtLeast(0)
                    CoastStart.Bridge -> frame
                }
                assertEquals(240f * (1f - exp(-5f * elapsed / hz)), position, 0.001f)
            } while (waiting || motion.speed > 15f)
            val peak = steps.indexOf(steps.max())
            val normal = 1200f / hz
            assertTrue(steps[peak] > steps[peak + 1])
            assertTrue(steps[peak] > steps.getOrElse(peak - 1) { 0f })
            assertTrue(abs(steps[peak] - normal) < normal / 10 || start == CoastStart.Catchup)
            assertEquals(237f, position, 0.3f)
        }
    }

    @Test
    fun restSlowAndResumption() {
        for (hz in listOf(60, 120)) for (start in CoastStart.entries) {
            val config = CoastConfig(start = start)
            val wheel = WheelBurst(config)
            repeat(6) {
                wheel.record(it * 10L, 0.6f, false)
                wheel.measure(12f)
            }
            val motion = CoastMotion(config)
            val ahead = motion.waitFrame(1000000000L / hz, wheel.bridgeSpeed(12f))
            wheel.predict(ahead)
            wheel.record(70, 0.75f, false)
            val net = wheel.netInput(15f)
            assertTrue(net >= 0f)
            assertEquals(30f, ahead + net + wheel.netInput(15f), 0.001f)
            repeat(12) {
                wheel.record(80L + it * 10, 0.01f, false)
                wheel.measure(0.2f)
                assertEquals(0f, wheel.bridgeSpeed(0.2f))
                assertEquals(0.2f, wheel.netInput(0.2f))
            }
            assertEquals(0f, wheel.launchVelocity(1f, false))
        }
    }
}
