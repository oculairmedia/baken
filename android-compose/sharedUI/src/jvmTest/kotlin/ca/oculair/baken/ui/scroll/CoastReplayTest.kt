package ca.oculair.baken.ui.scroll

import kotlin.test.Test
import kotlin.test.assertEquals

class CoastReplayTest {
    // touchpad-20261230-1157.txt, times relative to each swipe, 1024px viewport.
    @Test
    fun recordedSwipes() {
        replay(
            listOf(0 to .85f, 9 to .75f, 10 to .94f, 18 to 1.11f, 25 to .9f, 31 to 1.32f, 41 to 1.39f, 43 to -0f),
            5002.9272f,
            listOf(385.9281f, 453.6487f, 515.9546f, 573.2788f, 626.0197f, 674.5436f, 719.1877f),
        )
        replay(
            listOf(
                0 to -.32f, 13 to -.46f, 15 to -.47f, 23 to -.55f, 31 to -.71f, 35 to -.65f, 47 to -.96f,
                49 to -.7f, 62 to -.93f, 63 to -.95f, 70 to -.79f, 79 to -.82f, 84 to -.91f, 96 to -1.06f,
                98 to -.83f, 104 to -.45f, 116 to -0f,
            ),
            -3458.4612f,
            listOf(-476.1074f, -522.9217f, -565.993f, -605.6205f, -642.0797f, -675.6236f, -706.4855f),
        )
    }

    private fun replay(events: List<Pair<Int, Float>>, speed: Float, positions: List<Float>) {
        val wheel = WheelBurst()
        var position = 0f
        for ((time, units) in events) {
            wheel.record(time.toLong(), units, false)
            wheel.measure(units * 32)
            position += units * 32
        }
        val motion = CoastMotion(wheel.config)
        motion.begin(wheel.launchVelocity(events.dropLast(1).last().second * 32, false))
        assertEquals(speed, motion.speed, .001f)
        positions.forEachIndexed { index, expected ->
            position += motion.advance((index + 2) * 1_000_000_000L / 60)
            assertEquals(expected, position, .001f)
        }
    }
}
