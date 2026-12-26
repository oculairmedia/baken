package ca.oculair.baken.ui.input

import androidx.compose.ui.input.pointer.PointerIcon

/**
 * The platform's cursors for handles. Platforms without native cursors use [DefaultHandleCursors], so
 * every handle there shows the default arrow.
 */
interface HandleCursors {
    /** The cursor over a resize handle dragging in [direction]. */
    fun resize(direction: ResizeDirection): PointerIcon

    /** The cursor over a drag-to-move handle. */
    val move: PointerIcon

    /** The cursor over something that can be picked up and dragged. */
    val grab: PointerIcon

    /** The cursor while something is being dragged. */
    val grabbing: PointerIcon

    /** The cursor over a place that refuses the current drag. */
    val notAllowed: PointerIcon
}

/** Every handle shows the default arrow: the fallback for platforms without native cursors. */
object DefaultHandleCursors : HandleCursors {
    override fun resize(direction: ResizeDirection): PointerIcon = PointerIcon.Default
    override val move: PointerIcon get() = PointerIcon.Default
    override val grab: PointerIcon get() = PointerIcon.Default
    override val grabbing: PointerIcon get() = PointerIcon.Default
    override val notAllowed: PointerIcon get() = PointerIcon.Default
}

/** This platform's handle cursors. */
expect val platformHandleCursors: HandleCursors

/** The cursor shown over a horizontal resize handle; platforms without one return the default. */
fun horizontalResizePointerIcon(): PointerIcon = platformHandleCursors.resize(ResizeDirection.Horizontal)

/** Which way a resize handle drags, for its cursor. */
enum class ResizeDirection { Horizontal, Vertical, DiagonalDown, DiagonalUp }

/**
 * The cursor over a resize handle dragging in [direction] (DiagonalDown = top-left/bottom-right,
 * DiagonalUp = top-right/bottom-left); platforms without one return the default.
 */
internal fun resizePointerIcon(direction: ResizeDirection): PointerIcon = platformHandleCursors.resize(direction)

/** The cursor over a drag-to-move handle; platforms without one return the default. */
internal fun movePointerIcon(): PointerIcon = platformHandleCursors.move

/** The cursor over something that can be picked up and dragged; platforms without one return the default. */
internal fun grabPointerIcon(): PointerIcon = platformHandleCursors.grab

/** The cursor while something is being dragged; platforms without one return the default. */
internal fun grabbingPointerIcon(): PointerIcon = platformHandleCursors.grabbing

/** The cursor over a place that refuses the current drag; platforms without one return the default. */
private fun notAllowedPointerIcon(): PointerIcon = platformHandleCursors.notAllowed
