package ca.oculair.baken.ui.scroll

import kotlin.math.abs
import kotlin.math.ln
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

private const val MAX_GAP_MS = 40L
private const val MIN_SAMPLES = 3

internal data class CoastConfig(
    val window: Long = 100,
    val gain: Float = 1f,
    /** Fast swipes reach about 11,500 px/s on a laptop pad; a lower limit starts the glide slower than the fingers. */
    val limit: Float = 16_000f,
    val friction: Float = 5f,
    val minimum: Float = 240f,
    val quiet: Long = 24L,
)

private data class Sample(val time: Long, val delta: Float)

internal class WheelBurst(val config: CoastConfig = CoastConfig(), private val log: ((String) -> Unit)? = null) {
    var pending: (() -> Unit)? = null
    val active get() = samples.isNotEmpty()

    /** Completes when the fingers leave the pad; the next movement replaces it. */
    var lifted = CompletableDeferred<Unit>()
        private set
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
    val tracing get() = log != null
    private var position = 0.0

    fun moved(delta: Float) {
        position += delta
        log?.invoke("deltaPx=$delta positionPx=$position")
    }

    fun frame(time: Long) {
        log?.invoke("frameNs=$time positionPx=$position")
    }

    fun start(time: Long, speed: Float) {
        log?.invoke("startNs=$time speedPxS=$speed positionPx=$position")
    }

    fun interrupt(isTouch: Boolean = false) {
        version++
        touch = isTouch
        samples.clear()
        units = 0f
        pixels = 0f
        remaining = 0f
        carry = 0f
    }

    fun measure(distance: Float) {
        if (active) pixels += abs(distance)
    }

    fun record(time: Long, delta: Float, ctrl: Boolean) {
        log?.invoke("eventMs=$time deltaUnits=$delta")
        // Wayland ends a finger scroll with a stop that arrives as a zero movement: the fingers left
        // the pad. It ends the wait for more input and must not cancel the glide it asks for.
        if (delta == 0f && !ctrl) {
            if (active) lifted.complete(Unit)
            return
        }
        prepareBurst(time - last, delta)
        // A whole step is a mouse notch, but only on its own: a running swipe can hit a whole number too.
        val notch = delta % 1f == 0f && !active
        if (ctrl || notch) return interrupt()
        append(time, delta)
    }

    private fun prepareBurst(gap: Long, delta: Float) {
        val continuing = delta * direction > 0
        val sameBurst = continuing && active
        if (gap !in 0..MAX_GAP_MS || !sameBurst) {
            val residual = if (gap in 0..500 && continuing) remaining else 0f
            interrupt()
            carry = residual
        }
    }

    private fun append(time: Long, delta: Float) {
        touch = false
        version++
        if (lifted.isCompleted) lifted = CompletableDeferred()
        direction = delta
        last = time
        units += abs(delta)
        samples.addLast(Sample(time, abs(delta)))
        while (samples.size > 1 && time - samples[1].time > config.window) samples.removeFirst()
    }

    // As in GTK gtkeventcontrollerscroll.c, average recent motion rather than a terminal pair.
    // First sample anchors time; its displacement predates the interval.
    private fun magnitude(reduced: Boolean): Float {
        if (reduced || samples.size < MIN_SAMPLES) return 0f
        val span = (last - samples.first().time).coerceAtLeast(32L)
        val distance = samples.fold(0f) { sum, sample -> sum + sample.delta } - samples.first().delta
        return distance * (pixels / units) * 1000 / span * config.gain
    }

    private fun velocity(speed: Float, reduced: Boolean): Float {
        val magnitude = magnitude(reduced)
        val boost = if (carry * speed > 0) minOf(abs(carry), magnitude) * 0.5f else 0f
        val launch = if (magnitude >= config.minimum) minOf(config.limit, magnitude + boost) else 0f
        val backwards = if (speed == 0f) direction < 0 else speed < 0
        return if (backwards) -launch else launch
    }

    fun launchVelocity(speed: Float, reduced: Boolean): Float {
        if (touch) return speed
        val signed = velocity(speed, reduced)
        val launch = abs(signed)
        val duration = ln(maxOf(launch, STOP_SPEED) / STOP_SPEED) / config.friction
        val distance = (launch - STOP_SPEED).coerceAtLeast(0f) / config.friction
        log?.invoke("speed=$launch distance=$distance seconds=$duration")
        interrupt()
        return signed
    }
}
