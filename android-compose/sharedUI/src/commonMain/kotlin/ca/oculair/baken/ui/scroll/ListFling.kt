package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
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
    wheelTarget(state).foundationVertical(state, flingBehavior = rememberListFling())
}

internal fun Modifier.horizontalScroll(state: ScrollState): Modifier = composed {
    wheelTarget(state, horizontal = true).foundationHorizontal(state, flingBehavior = rememberListFling())
}

@Composable
internal fun rememberListFling(): FlingBehavior {
    val decay = ScrollableDefaults.flingBehavior()
    return decay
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
    modifier = modifier.wheelTarget(state, reverseLayout), state = state, contentPadding = contentPadding,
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
): Modifier {
    val wheel = LocalWheel.current ?: return this
    if (LocalLettaReducedMotion.current) return this
    val scope = rememberCoroutineScope()
    return nestedScroll(remember(wheel, state, reverse, horizontal, scope) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val movement = if (horizontal) consumed.x else consumed.y
                if (source == NestedScrollSource.UserInput && movement != 0f && wheel.active) {
                    val ticket = ++wheel.ticket
                    scope.launch { wheel.coast(ticket, state, if (reverse) movement else -movement) }
                }
                return Offset.Zero
            }
        }
    })
}

private suspend fun WheelBurst.coast(owner: Long, state: ScrollableState, direction: Float) {
    var previous = withFrameNanos { it }
    if (ticket != owner) return
    var now = withFrameNanos { it }
    if (ticket != owner) return
    var speed = launchVelocity(direction, false)
    val generation = version
    while (abs(speed) > STOP && generation == version) {
        val next = speed * exp(-config.friction * (now - previous) / 1e9f)
        val step = (speed - next) / config.friction
        if (abs(state.dispatchRawDelta(step) - step) > 0.5f) break
        remaining = next
        speed = next
        previous = now
        now = withFrameNanos { it }
    }
    if (generation == version) remaining = 0f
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
    var ticket = 0L
    val active get() = samples.size >= MIN_SAMPLES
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
        ticket++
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
        if (!subpixelTail(delta)) ticket++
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
