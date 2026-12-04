package io.ak1.drawbox

import androidx.compose.runtime.Immutable
import androidx.compose.ui.input.pointer.PointerIcon

/**
 * The cursors [DrawBox] shows in the pan tool (and while Space holds a temporary pan): [idle] over
 * the board, [dragging] while a drag is moving it. Both default to the hand, which every platform
 * has; a host whose platform has open- and closed-hand cursors passes those instead.
 */
@Immutable
data class PanCursors(
    val idle: PointerIcon = PointerIcon.Hand,
    val dragging: PointerIcon = PointerIcon.Hand,
)
