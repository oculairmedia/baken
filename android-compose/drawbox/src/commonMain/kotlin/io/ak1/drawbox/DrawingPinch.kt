package io.ak1.drawbox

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
    private var multi = false
    private var awaitingLift = false

    fun update(changes: List<PointerInputChange>) {
        val fingers = changes.filter { it.pressed && it.type == PointerType.Touch }
        if (fingers.size >= 2) {
            if (fingers.all { it.isConsumed }) return
            pinch(fingers[0], fingers[1])
            changes.forEach { it.consume() }
        } else if (multi) {
            multi = false
            awaitingLift = fingers.isNotEmpty()
            if (!awaitingLift) fling.release(changes.first().uptimeMillis)
            changes.forEach { it.consume() }
        } else if (awaitingLift && fingers.isEmpty()) {
            awaitingLift = false
            fling.release(changes.first().uptimeMillis)
        }
    }

    private fun pinch(a: PointerInputChange, b: PointerInputChange) {
        val span = (a.position - b.position).getDistance()
        val midpoint = (a.position + b.position) / 2f
        if (multi) {
            if (distance > 1f && span > 1f) dispatch(Intent.ZoomBy(span / distance, midpoint))
            dispatch(Intent.PanBy(midpoint - center))
            fling.track(a.uptimeMillis, midpoint)
        } else {
            multi = true
            awaitingLift = false
            fling.begin(a.uptimeMillis, midpoint)
            if (state().marqueeRect != null) dispatch(Intent.SetMarqueeRect(null))
        }
        distance = span
        center = midpoint
    }
}
