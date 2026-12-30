package ca.oculair.baken.ui.scroll

import kotlin.math.exp

internal enum class CoastStart { Catchup, Smooth, Bridge }

/** One integration clock across prediction and decay. Waiting frames are invisible to catchup. */
internal class CoastMotion(private val config: CoastConfig) {
    var anchor = 0L
    var speed = 0f
        private set

    fun waitFrame(time: Long, estimate: Float): Float {
        if (config.start == CoastStart.Catchup) return 0f
        if (config.start == CoastStart.Bridge && estimate != 0f) {
            begin(estimate)
            return advance(time)
        }
        anchor = time
        return 0f
    }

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
