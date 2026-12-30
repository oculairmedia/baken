package ca.oculair.baken.ui.scroll

import kotlin.math.exp

internal const val STOP_SPEED = 15f

/** The first frame includes the wait since the last input. */
internal class CoastMotion(private val config: CoastConfig) {
    var anchor = 0L
    var speed = 0f
        private set

    fun begin(velocity: Float) {
        if (speed == 0f) speed = velocity
    }

    fun advance(time: Long): Float {
        val next = speed * exp(-config.friction * (time - anchor) / 1e9f)
        val distance = (speed - next) / config.friction
        speed = next
        anchor = time
        return distance
    }
}
