package io.ak1.drawbox

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.presentation.PanFling
import kotlin.math.abs
import kotlin.math.round

/** Routes board wheel and native trackpad events for the lifetime of the pointer input coroutine. */
internal fun Modifier.viewportPointerGestures(wheelFling: PanFling, onIntent: (Intent) -> Unit): Modifier =
    pointerInput(wheelFling) {
        val gestures = ViewportPointerGestures(wheelFling, onIntent)
        awaitPointerEventScope {
            while (true) gestures.handle(awaitPointerEvent())
        }
    }

private class ViewportPointerGestures(
    private val wheelFling: PanFling,
    private val onIntent: (Intent) -> Unit,
) {
    private var burstPan = Offset.Zero
    private var burstIsTrackpad = false

    fun handle(event: PointerEvent) {
        val change = event.unconsumedChange() ?: return
        val intent = if (event.type == PointerEventType.Scroll) {
            handleWheel(event, change)
        } else {
            val nativeIntent = nativeViewportIntent(event.type, change) ?: return
            // Native pan includes any OS momentum.
            wheelFling.stop()
            nativeIntent
        }
        intent?.let(onIntent)
        change.consume()
    }

    private fun handleWheel(event: PointerEvent, change: PointerInputChange): Intent? {
        val delta = change.scrollDelta
        val modifiers = event.keyboardModifiers
        return when {
            modifiers.isCtrlPressed -> {
                wheelFling.stop()
                if (delta.y == 0f) null else Intent.ZoomBy(if (delta.y < 0f) 1.1f else 1f / 1.1f, change.position)
            }
            modifiers.isShiftPressed -> {
                wheelFling.stop()
                // A shifted wheel may already report a horizontal delta.
                val sideways = if (delta.x != 0f) delta.x else delta.y
                Intent.PanBy(Offset(-sideways * 50f, 0f))
            }
            else -> {
                val step = delta * -50f
                trackWheelPan(change, step)
                Intent.PanBy(step)
            }
        }
    }

    private fun trackWheelPan(change: PointerInputChange, step: Offset) {
        if (!wheelFling.awaitingIdle) {
            wheelFling.begin(change.uptimeMillis, Offset.Zero)
            burstPan = Offset.Zero
            burstIsTrackpad = false
        }
        burstPan += step
        burstIsTrackpad = burstIsTrackpad || isTrackpadStep(change.scrollDelta)
        wheelFling.track(change.uptimeMillis, burstPan)
        wheelFling.releaseWhenIdle(WHEEL_COAST_IDLE_MS, coast = burstIsTrackpad)
    }
}

private fun PointerEvent.unconsumedChange(): PointerInputChange? = changes.firstOrNull()?.takeUnless { it.isConsumed }

private fun nativeViewportIntent(type: PointerEventType, change: PointerInputChange): Intent? = when (type) {
    // Native pan is already in pixels. Its sign matches scrollDelta, so the viewport moves opposite.
    PointerEventType.PanMove -> Intent.PanBy(-change.panOffset)
    PointerEventType.ScaleChange -> change.scaleFactor.takeIf { it != 1f }?.let {
        Intent.ZoomBy(it, change.position)
    }
    else -> null
}

/** A classic wheel reports whole notches on one axis, while a trackpad also reports fractions or both axes. */
internal fun isTrackpadStep(delta: Offset): Boolean {
    fun fractional(value: Float) = value != 0f && abs(value - round(value)) > 1e-3f
    return fractional(delta.x) || fractional(delta.y) || (delta.x != 0f && delta.y != 0f)
}

/** Time after the last legacy scroll event before the wheel burst can begin to coast. */
private const val WHEEL_COAST_IDLE_MS = 60L
