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
        val nib = changes.firstOrNull { it.type == PointerType.Stylus && (it.pressed || it.previousPressed) } ?: return false
        if (!following && changes.none { it.type == PointerType.Touch }) return false
        val drawing = state()
        if (drawing.effectiveMode != Mode.PEN) return false
        val viewport = drawing.viewport
        if (!following && (!dragging || !nib.previousPressed)) {
            val start = down?.takeIf { it.id == nib.id } ?: nib
            dispatch(Intent.InsertNewPath(viewport.screenToWorld(start.position)))
        }
        dispatch(Intent.UpdateLatestPath(viewport.screenToWorld(nib.position), nib.pressureMultiplier()))
        following = nib.pressed
        if (!following) dispatch(Intent.EndTransform)
        changes.forEach { it.consume() }
        return true
    }
}
