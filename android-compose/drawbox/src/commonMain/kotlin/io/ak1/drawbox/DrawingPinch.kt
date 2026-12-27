package io.ak1.drawbox

import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.domain.model.State
import androidx.compose.ui.geometry.Offset
import io.ak1.drawbox.presentation.PanFling

/** DrawBox's own pinch for hosts that do not handle it across sibling layers. */
internal class DrawingPinch(
    private val fling: PanFling,
    private val state: () -> State,
    private val dispatch: (Intent) -> Unit,
) {
    private var distance = 0f
    private var center = Offset.Zero
    private var pair: Pair<PointerId, PointerId>? = null
    private var awaitingLift = false

    fun cancel() {
        pair = null
        awaitingLift = false
    }

    fun update(changes: List<PointerInputChange>) {
        val fingers = changes.filter { it.isPressedFinger() }
        if (fingers.size < 2) return finish(changes, fingers.isEmpty())
        if (fingers.all { it.isConsumed }) return
        val ordered = fingers.sortedBy { it.id.value }
        pinch(ordered[0], ordered[1])
        changes.forEach { it.consume() }
    }

    private fun PointerInputChange.isPressedFinger(): Boolean = pressed && type == PointerType.Touch

    private fun finish(changes: List<PointerInputChange>, released: Boolean) {
        if (pair != null) {
            pair = null
            awaitingLift = !released
            if (!awaitingLift) fling.release(changes.first().uptimeMillis)
            changes.forEach { it.consume() }
        } else if (awaitingLift && released) {
            awaitingLift = false
            fling.release(changes.first().uptimeMillis)
        }
    }

    private fun pinch(a: PointerInputChange, b: PointerInputChange) {
        val span = (a.position - b.position).getDistance()
        val midpoint = (a.position + b.position) / 2f
        val current = a.id to b.id
        if (pair == current) move(a.uptimeMillis, midpoint, span) else begin(a.uptimeMillis, midpoint)
        pair = current
        distance = span
        center = midpoint
    }

    private fun begin(time: Long, midpoint: Offset) {
        awaitingLift = false
        fling.begin(time, midpoint)
        if (state().marqueeRect != null) dispatch(Intent.SetMarqueeRect(null))
    }

    private fun move(time: Long, midpoint: Offset, span: Float) {
        if (distance > 1f && span > 1f) dispatch(Intent.ZoomBy(span / distance, midpoint))
        dispatch(Intent.PanBy(midpoint - center))
        fling.track(time, midpoint)
    }
}
