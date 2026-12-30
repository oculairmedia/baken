package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.horizontalScroll as foundationHorizontal
import androidx.compose.foundation.verticalScroll as foundationVertical
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion
import androidx.compose.runtime.withFrameNanos
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

internal val LocalWheel = staticCompositionLocalOf<WheelBurst?> { null }

internal fun Modifier.verticalScroll(state: ScrollState): Modifier = composed {
    foundationVertical(state, flingBehavior = rememberListFling())
}

internal fun Modifier.horizontalScroll(state: ScrollState): Modifier = composed {
    foundationHorizontal(state, flingBehavior = rememberListFling())
}

@Composable
internal fun rememberListFling(): FlingBehavior {
    val decay = ScrollableDefaults.flingBehavior()
    val wheel = LocalWheel.current ?: return decay
    val reduced = LocalLettaReducedMotion.current
    return remember(decay, wheel, reduced) { WheelFling(decay, wheel, reduced) }
}

// Foundation skips its default marker for mouse wheels. Keep its decay and nested scroll scope.
private class WheelFling(
    private val decay: FlingBehavior,
    private val wheel: WheelBurst,
    private val reduced: Boolean,
) : FlingBehavior {
    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        if (wheel.touch) return with(decay) { performFling(initialVelocity) }
        val velocity = wheel.launchVelocity(initialVelocity, reduced)
        val version = wheel.version
        var speed = velocity
        var previous = if (speed != 0f) withFrameNanos { it } else 0L
        while (abs(speed) > STOP && version == wheel.version) {
            val now = withFrameNanos { it }
            if (version != wheel.version) return 0f
            val next = speed * exp(-wheel.config.friction * (now - previous) / 1e9f)
            val step = (speed - next) / wheel.config.friction
            if (abs(scrollBy(step) - step) > 0.5f) break
            wheel.remaining = next
            speed = next
            previous = now
        }
        if (version == wheel.version) wheel.remaining = 0f
        return 0f
    }
}

private const val STOP = 15f
private const val MAX_GAP_MS = 40L
private const val MIN_SAMPLES = 3

internal data class CoastConfig(
    val window: Long = 100,
    val gain: Float = 1f,
    val limit: Float = 6000f,
    val friction: Float = 5f,
    val minimum: Float = 240f,
)

private data class Sample(val time: Long, val delta: Float)

internal class WheelBurst(val config: CoastConfig = CoastConfig(), private val log: ((String) -> Unit)? = null) {
    var version = 0L
        private set
    var touch = false
        private set
    var remaining = 0f
    private var carry = 0f
    private val samples = ArrayDeque<Sample>()
    private var units = 0f
    private var pixels = 0f
    private var last = 0L
    private var direction = 0f
    private val trace = log?.let { StringBuilder() }

    fun interrupt(isTouch: Boolean = false) {
        version++
        touch = isTouch
        samples.clear()
        trace?.clear()
        units = 0f
        pixels = 0f
        remaining = 0f
        carry = 0f
    }

    // Foundation's nested pre-scroll is already in content pixels, including compositor
    // scaling and LinuxGnomeConfig's sqrt(viewport). Integrate even animated substeps:
    // MouseWheelScrollingLogic drains them before calling performFling.
    fun measure(distance: Float) {
        if (samples.isNotEmpty()) pixels += abs(distance)
    }

    // Foundation can abort dispatch (including onScrollStopped) on a subpixel tail.
    // Keep its timestamp for velocity but leave the pending wheel transaction intact.
    fun subpixelTail(delta: Float): Boolean = samples.size >= MIN_SAMPLES &&
        direction * delta > 0 && pixels > 0 && abs(delta) * pixels / units < 0.5f

    fun record(time: Long, delta: Float, ctrl: Boolean) {
        val gap = time - last
        if (gap !in 0..MAX_GAP_MS || delta * direction <= 0 || samples.isEmpty()) {
            val residual = if (gap in 0..500 && delta * direction > 0) remaining else 0f
            interrupt()
            carry = residual
        }
        if (ctrl || delta % 1f == 0f) return interrupt()
        touch = false
        version++
        direction = delta
        last = time
        units += abs(delta)
        trace?.append(time)?.append(':')?.append(delta)?.append(',')
        samples.addLast(Sample(time, abs(delta)))
        while (samples.size > 1 && time - samples[1].time > config.window) samples.removeFirst()
    }

    // As in GTK gtkeventcontrollerscroll.c, average recent motion rather than a terminal pair.
    // First sample anchors time; its displacement predates the interval.
    fun launchVelocity(speed: Float, reduced: Boolean): Float {
        if (touch) return speed
        val magnitude = if (!reduced && samples.size >= MIN_SAMPLES) {
            val span = (last - samples.first().time).coerceAtLeast(32L)
            val distance = samples.fold(0f) { sum, sample -> sum + sample.delta } - samples.first().delta
            distance * (pixels / units) * 1000 / span * config.gain
        } else 0f
        val boost = if (carry * speed > 0) minOf(abs(carry), magnitude) * 0.5f else 0f
        val launch = if (magnitude >= config.minimum) minOf(config.limit, magnitude + boost) else 0f
        val duration = ln(maxOf(launch, STOP) / STOP) / config.friction
        val distance = (launch - STOP).coerceAtLeast(0f) / config.friction
        log?.invoke("events=$trace speed=$launch distance=$distance seconds=$duration")
        interrupt()
        return if (speed < 0 || (speed == 0f && direction < 0)) -launch else launch
    }
}
