package io.ak1.drawbox

import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.domain.model.State
import io.ak1.drawbox.domain.model.Mode
import io.ak1.drawbox.domain.model.effectiveMode

/** Compose can hand a drag to a remaining finger. A mixed stroke ends at the nib's own lift. */
internal class MixedPenStroke(private val state: () -> State, private val dispatch: (Intent) -> Unit) {
    private var following = false

    fun follow(changes: List<PointerInputChange>, down: PointerInputChange?, dragging: Boolean): Boolean {
        val nib = changes.firstOrNull { it.isNib() } ?: return false
        if (!following && changes.none { it.type == PointerType.Touch }) return false
        val drawing = state()
        if (drawing.effectiveMode != Mode.PEN) {
            finishIfLifted(nib)
            return false
        }
        val viewport = drawing.viewport
        if (needsPath(dragging, nib)) {
            val start = down?.takeIf { it.id == nib.id } ?: nib
            dispatch(Intent.InsertNewPath(viewport.screenToWorld(start.position)))
        }
        dispatch(Intent.UpdateLatestPath(viewport.screenToWorld(nib.position), nib.pressureMultiplier()))
        finishSample(nib)
        changes.forEach { it.consume() }
        return true
    }

    private fun finishIfLifted(nib: PointerInputChange) {
        if (following && !nib.pressed) finishSample(nib)
    }

    private fun finishSample(nib: PointerInputChange) {
        following = nib.pressed
        if (!following) dispatch(Intent.EndTransform)
    }

    private fun needsPath(dragging: Boolean, nib: PointerInputChange): Boolean {
        if (following) return false
        return !dragging || !nib.previousPressed
    }

    private fun PointerInputChange.isNib(): Boolean {
        if (type != PointerType.Stylus) return false
        return pressed || previousPressed
    }
}

/** Leave the nib/eraser unconsumed and do not hand off to fingers still down when it lifts. */
internal class PenTouchGuard {
    private var blocking = false

    fun consumeTouch(changes: List<PointerInputChange>): Boolean {
        val penDown = changes.any { it.pressed && it.isPenEnd() }
        if (!blocking && !penDown) return false
        changes.forEach { if (it.type == PointerType.Touch) it.consume() }
        blocking = changes.any { it.pressed }
        return true
    }

    private fun PointerInputChange.isPenEnd(): Boolean = type == PointerType.Stylus || type == PointerType.Eraser
}
