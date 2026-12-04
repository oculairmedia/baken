package com.letta.mobile.ui.components

import androidx.compose.ui.input.pointer.PointerIcon
import dev.nucleusframework.window.tao.TaoPointerIcons

// The desktop runs in Nucleus Tao windows, which map only a few AWT cursors and show the arrow for
// the rest, so every cursor here is one of Tao's native icons. Tao has no diagonal resize cursor:
// a corner handle resizes both ways at once, so it shows the four-way move cursor.

actual fun horizontalResizePointerIcon(): PointerIcon = TaoPointerIcons.ResizeEastWest

actual fun resizePointerIcon(direction: ResizeDirection): PointerIcon = when (direction) {
    ResizeDirection.Horizontal -> TaoPointerIcons.ResizeEastWest
    ResizeDirection.Vertical -> TaoPointerIcons.ResizeNorthSouth
    ResizeDirection.DiagonalDown, ResizeDirection.DiagonalUp -> TaoPointerIcons.Move
}

actual fun movePointerIcon(): PointerIcon = TaoPointerIcons.Move

actual fun grabPointerIcon(): PointerIcon = TaoPointerIcons.Grab

actual fun grabbingPointerIcon(): PointerIcon = TaoPointerIcons.Grabbing

actual fun notAllowedPointerIcon(): PointerIcon = TaoPointerIcons.NotAllowed
