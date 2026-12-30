package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.horizontalScroll as foundationHorizontal
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.foundation.verticalScroll as foundationVertical
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollDispatcher
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val LocalWheel = staticCompositionLocalOf<WheelBurst?> { null }

internal fun Modifier.verticalScroll(state: ScrollState): Modifier = composed {
    wheelTarget(state).foundationVertical(state)
}

internal fun Modifier.horizontalScroll(state: ScrollState): Modifier = composed {
    wheelTarget(state, horizontal = true).foundationHorizontal(state)
}

@Composable
internal fun WheelColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    reverseLayout: Boolean = false,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    verticalArrangement: Arrangement.Vertical = if (reverseLayout) Arrangement.Bottom else Arrangement.Top,
    overscrollEffect: OverscrollEffect? = rememberOverscrollEffect(),
    content: LazyListScope.() -> Unit,
) = LazyColumn(
    modifier = modifier.wheelTarget(state, reverseLayout, effect = overscrollEffect), state = state, contentPadding = contentPadding,
    horizontalAlignment = horizontalAlignment, reverseLayout = reverseLayout,
    verticalArrangement = verticalArrangement, overscrollEffect = overscrollEffect,
    content = content,
)

@Composable
internal fun WheelRow(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    content: LazyListScope.() -> Unit,
) = LazyRow(
    modifier = modifier.wheelTarget(state, horizontal = true), state = state, contentPadding = contentPadding,
    horizontalArrangement = horizontalArrangement, verticalAlignment = verticalAlignment, content = content,
)

// Leave Foundation's default marker in place: touch keeps its native decay and wheel
// completion after ScrollProgressTimeout cannot launch a second fling.
@Composable
internal fun Modifier.wheelTarget(
    state: ScrollableState,
    reverse: Boolean = false,
    horizontal: Boolean = false,
    effect: OverscrollEffect? = null,
): Modifier {
    val wheel = LocalWheel.current ?: return this
    if (LocalLettaReducedMotion.current) return this
    val scope = rememberCoroutineScope()
    val target = remember(state, reverse, horizontal, effect) { WheelTarget(state, reverse, horizontal, effect) }
    return nestedScroll(target, target.dispatcher).pointerInput(wheel, target) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull()
                if (event.type == PointerEventType.Scroll && wheel.active && change != null) {
                    val step = change.wheelStep(horizontal, if (horizontal) size.width else size.height)
                    if (target.accepts(step) && (!change.isConsumed || wheel.pending != null)) {
                        // Initial visits parents first. The deepest eligible child replaces the
                        // candidate; the window commits just one mutation in Final.
                        change.consume()
                        wheel.pending = {
                            scope.launch(start = CoroutineStart.UNDISPATCHED) { target.move(wheel, step) }
                        }
                    }
                }
            }
        }
    }
}

private class WheelTarget(
    val state: ScrollableState,
    val reverse: Boolean,
    val horizontal: Boolean,
    val effect: OverscrollEffect?,
) : NestedScrollConnection {
    val dispatcher = NestedScrollDispatcher()
    private fun content(step: Float) = if (reverse) -step else step
    private fun axis(offset: Offset) = if (horizontal) offset.x else offset.y
    private fun vector(amount: Float) = if (horizontal) Offset(amount, 0f) else Offset(0f, amount)

    fun accepts(step: Float): Boolean = when {
        content(step) > 0 -> state.canScrollForward
        content(step) < 0 -> state.canScrollBackward
        else -> false
    }

    private fun ScrollScope.moveBy(step: Float, source: NestedScrollSource): Float {
        fun consume(delta: Offset): Offset {
            val pre = dispatcher.dispatchPreScroll(delta, source)
            val own = vector(-content(scrollBy(-content(axis(delta - pre)))))
            val post = dispatcher.dispatchPostScroll(own, delta - pre - own, source)
            return pre + own + post
        }
        val delta = vector(-step)
        return -axis(effect?.applyToScroll(delta, source, ::consume) ?: consume(delta))
    }

    suspend fun move(wheel: WheelBurst, step: Float) = kotlinx.coroutines.coroutineScope {
        val owner = wheel.version
        val quiet = launch(start = CoroutineStart.UNDISPATCHED) { delay(wheel.config.quiet) }
        // Lifted fingers end the wait at once; without that signal it runs out as before.
        val lift = wheel.lifted.invokeOnCompletion { quiet.cancel() }
        quiet.invokeOnCompletion { lift.dispose() }
        val motion = CoastMotion(wheel.config)
        state.scroll(MutatePriority.UserInput) {
            if (owner != wheel.version) return@scroll
            wheel.measure(step)
            wheel.moved(moveBy(wheel.netInput(step), NestedScrollSource.UserInput))
            motion.anchor = withFrameNanos { it }
            wheel.frame(motion.anchor)
            if (wheel.tracing || wheel.config.start != CoastStart.Catchup) {
                val frames = launch {
                    while (!quiet.isCompleted) {
                        val time = withFrameNanos { it }
                        if (owner != wheel.version) break
                        val advance = motion.waitFrame(time, wheel.bridgeSpeed(step))
                        if (advance != 0f) wheel.predict(moveBy(advance, NestedScrollSource.SideEffect))
                        wheel.frame(time)
                    }
                }
                quiet.join()
                frames.cancel()
            } else quiet.join()
        }
        if (owner == wheel.version) state.scroll {
            var now = withFrameNanos { it }
            if (owner != wheel.version) return@scroll
            motion.begin(wheel.launchVelocity(step, false))
            wheel.start(now, motion.speed)
            val generation = wheel.version
            while (abs(motion.speed) > STOP && generation == wheel.version) {
                val distance = motion.advance(now)
                val consumed = moveBy(distance, NestedScrollSource.SideEffect)
                wheel.moved(consumed)
                wheel.frame(now)
                if (abs(consumed - distance) > 0.5f) break
                wheel.remaining = motion.speed
                now = withFrameNanos { it }
            }
            if (generation == wheel.version) wheel.remaining = 0f
        }
    }
}



// DesktopScrollable.LinuxGnomeConfig scales fractional units by sqrt(viewport).
private fun PointerInputChange.wheelStep(horizontal: Boolean, extent: Int): Float {
    val delta = scrollDelta
    if (horizontal != (abs(delta.x) > abs(delta.y))) return 0f
    return (if (horizontal) delta.x else delta.y) * sqrt(extent.toFloat())
}

private const val STOP = 15f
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
    val start: CoastStart = CoastStart.Catchup,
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
    private var ahead = 0f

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
        ahead = 0f
    }

    fun predict(distance: Float) {
        ahead += distance
        moved(distance)
    }

    fun netInput(step: Float): Float {
        val paid = if (step * ahead > 0) minOf(abs(ahead), abs(step)) * kotlin.math.sign(step) else 0f
        ahead -= paid
        return step - paid
    }

    fun bridgeSpeed(step: Float): Float {
        if (config.start != CoastStart.Bridge || samples.size < MIN_SAMPLES) return 0f
        val elapsed = last - samples[samples.size - 2].time
        if (elapsed <= 0 || abs(step) * 1000 / elapsed <= config.minimum) return 0f
        return velocity(step, false)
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
        val gap = time - last
        if (gap !in 0..MAX_GAP_MS || delta * direction <= 0 || samples.isEmpty()) {
            val residual = if (gap in 0..500 && delta * direction > 0) remaining else 0f
            interrupt()
            carry = residual
        }
        // A whole step is a mouse notch, but only on its own: a running swipe can hit a whole number too.
        if (ctrl || (delta % 1f == 0f && samples.isEmpty())) return interrupt()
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
    private fun velocity(speed: Float, reduced: Boolean): Float {
        if (touch) return speed
        val magnitude = if (!reduced && samples.size >= MIN_SAMPLES) {
            val span = (last - samples.first().time).coerceAtLeast(32L)
            val distance = samples.fold(0f) { sum, sample -> sum + sample.delta } - samples.first().delta
            distance * (pixels / units) * 1000 / span * config.gain
        } else 0f
        val boost = if (carry * speed > 0) minOf(abs(carry), magnitude) * 0.5f else 0f
        val launch = if (magnitude >= config.minimum) minOf(config.limit, magnitude + boost) else 0f
        return if (speed < 0 || (speed == 0f && direction < 0)) -launch else launch
    }

    fun launchVelocity(speed: Float, reduced: Boolean): Float {
        if (touch) return speed
        val signed = velocity(speed, reduced)
        val launch = abs(signed)
        val duration = ln(maxOf(launch, STOP) / STOP) / config.friction
        val distance = (launch - STOP).coerceAtLeast(0f) / config.friction
        log?.invoke("speed=$launch distance=$distance seconds=$duration")
        interrupt()
        return signed
    }
}
