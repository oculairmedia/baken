package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.layout.LayoutCoordinates

internal class ComposerAnchors<T : Any> {
    var height by mutableIntStateOf(0)
    var dock by mutableStateOf<LayoutCoordinates?>(null)
    var page by mutableStateOf<LayoutCoordinates?>(null)
    var mini by mutableStateOf<T?>(null)

    /**
     * Where the dock's place is drawn now. The card opens by a scale, which lays nothing out again, so this is what
     * tells the bar to follow it.
     */
    private var dockDrawnAt by mutableStateOf(Rect.Zero)

    fun dockMoved(node: LayoutCoordinates) {
        dockDrawnAt = Rect(node.localToRoot(Offset.Zero), node.localToRoot(Offset(node.size.width.toFloat(), node.size.height.toFloat())))
    }

    /** How large the dock's place is drawn against its layout: below 1 while its card grows out of the head. */
    fun dockScale(root: LayoutCoordinates?): Float {
        val node = dock?.takeIf { it.isAttached && it.size.width > 0 } ?: return 1f
        val drawn = root.bounds(node) ?: return 1f
        return (drawn.width / node.size.width).takeIf { it > 0f } ?: 1f
    }

    private fun LayoutCoordinates?.bounds(node: LayoutCoordinates?): Rect? {
        if (node?.isAttached != true) return null
        // Before the first measurement the spacer has zero height. Bounding-box
        // conversion collapses an empty rectangle to the origin, losing even its width.
        val origin = this?.localPositionOf(node, Offset.Zero) ?: return null
        val end = localPositionOf(node, Offset(node.size.width.toFloat(), node.size.height.toFloat()))
        return Rect(origin, end)
    }

    private val track = ComposerTrack()

    /** Where the bar goes now. [foot] stands in while no place is known: the full chat is never without its bar. */
    fun target(root: LayoutCoordinates?, progress: Float, foot: Rect?): Rect? {
        // Read so that a card growing by its scale alone places the bar again.
        dockDrawnAt
        val from = root.bounds(dock)
        val to = root.bounds(page)
        return track.place(from, to, progress) ?: foot
    }
}

/** A late layer joins at the current rectangle, not at its nominal point along the trip. */
internal class ComposerTrack {
    private var last: Rect? = null
    private var waiting = false
    private var resume: Rect? = null
    private var pivot = 0f

    fun place(from: Rect?, to: Rect?, progress: Float): Rect? {
        val next = when {
            progress <= 0f -> endpoint(from)
            progress >= 1f -> endpoint(to)
            from == null || to == null -> {
                waiting = true
                last ?: from ?: to
            }
            else -> follow(from, to, progress)
        }
        last = next
        return next
    }

    private fun endpoint(rect: Rect?): Rect? {
        waiting = false
        resume = null
        return rect
    }

    private fun follow(from: Rect, to: Rect, progress: Float): Rect {
        if (waiting) {
            pivot = progress
            resume = last
            waiting = false
        }
        val origin = resume ?: return lerp(from, to, progress)
        return if (progress < pivot) lerp(from, origin, progress / pivot)
        else lerp(origin, to, (progress - pivot) / (1f - pivot))
    }
}
