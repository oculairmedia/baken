package ca.oculair.baken.ui.input

import androidx.compose.ui.input.pointer.PointerIcon
import dev.nucleusframework.window.tao.TaoPointerIcons

// The desktop runs in Nucleus Tao windows, which map only a few AWT cursors and show the arrow for
// the rest, so every cursor here is one of Tao's native icons. Tao has no diagonal resize cursor:
// a corner handle resizes both ways at once, so it shows the four-way move cursor.

internal actual val platformHandleCursors: HandleCursors = object : HandleCursors {
    override fun resize(direction: ResizeDirection): PointerIcon = when (direction) {
        ResizeDirection.Horizontal -> TaoPointerIcons.ResizeEastWest
        ResizeDirection.Vertical -> TaoPointerIcons.ResizeNorthSouth
        ResizeDirection.DiagonalDown, ResizeDirection.DiagonalUp -> TaoPointerIcons.Move
    }
    override val move: PointerIcon get() = TaoPointerIcons.Move
    override val grab: PointerIcon get() = TaoPointerIcons.Grab
    override val grabbing: PointerIcon get() = TaoPointerIcons.Grabbing
    override val notAllowed: PointerIcon get() = TaoPointerIcons.NotAllowed
}
