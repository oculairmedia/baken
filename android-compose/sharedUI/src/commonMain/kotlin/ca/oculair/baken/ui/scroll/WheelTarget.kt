package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollDispatcher
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
                if (event.type == PointerEventType.Scroll && wheel.active) {
                    event.changes.firstOrNull()?.let { target.offer(it, size, wheel, scope) }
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

    // Initial visits parents first. The deepest eligible child replaces the
    // candidate; the window commits just one mutation in Final.
    fun offer(change: PointerInputChange, size: IntSize, wheel: WheelBurst, scope: CoroutineScope) {
        val step = change.wheelStep(horizontal, if (horizontal) size.width else size.height)
        if (!accepts(step)) return
        if (change.isConsumed && wheel.pending == null) return
        change.consume()
        wheel.pending = {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { move(wheel, step) }
        }
    }

    private fun accepts(step: Float): Boolean = when {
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

    private suspend fun move(wheel: WheelBurst, step: Float) = kotlinx.coroutines.coroutineScope {
        val owner = wheel.version
        val quiet = launch(start = CoroutineStart.UNDISPATCHED) { delay(wheel.config.quiet) }
        // Lifted fingers end the wait at once; without that signal it runs out as before.
        val lift = wheel.lifted.invokeOnCompletion { quiet.cancel() }
        quiet.invokeOnCompletion { lift.dispose() }
        val motion = CoastMotion(wheel.config)
        state.scroll(MutatePriority.UserInput) {
            if (owner != wheel.version) return@scroll
            wheel.measure(step)
            wheel.moved(moveBy(step, NestedScrollSource.UserInput))
            motion.anchor = withFrameNanos { it }
            wheel.frame(motion.anchor)
            if (wheel.tracing) traceWait(wheel, owner, quiet) else quiet.join()
        }
        if (owner == wheel.version) coast(wheel, step, owner, motion)
    }

    private suspend fun traceWait(wheel: WheelBurst, owner: Long, quiet: Job) = kotlinx.coroutines.coroutineScope {
        val frames = launch {
            while (!quiet.isCompleted) {
                val time = withFrameNanos { it }
                if (owner != wheel.version) break
                wheel.frame(time)
            }
        }
        quiet.join()
        frames.cancel()
    }

    private suspend fun coast(wheel: WheelBurst, step: Float, owner: Long, motion: CoastMotion) {
        state.scroll {
            var now = withFrameNanos { it }
            if (owner != wheel.version) return@scroll
            motion.begin(wheel.launchVelocity(step, false))
            wheel.start(now, motion.speed)
            val generation = wheel.version
            while (abs(motion.speed) > STOP_SPEED && generation == wheel.version) {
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
