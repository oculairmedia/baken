package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.layout.LayoutCoordinates

internal class ComposerAnchors<T : Any> {
    var height by mutableIntStateOf(0)
    var dock by mutableStateOf<LayoutCoordinates?>(null)
    var page by mutableStateOf<LayoutCoordinates?>(null)
    var mini by mutableStateOf<T?>(null)

    private fun LayoutCoordinates?.bounds(node: LayoutCoordinates?): Rect? {
        if (node?.isAttached != true) return null
        // Before the first measurement the spacer has zero height. Bounding-box
        // conversion collapses an empty rectangle to the origin, losing even its width.
        val origin = this?.localPositionOf(node, Offset.Zero) ?: return null
        return Rect(origin, node.size.toSize())
    }

    private val track = ComposerTrack()

    /** Where the bar goes now. [foot] stands in while no place is known: the full chat is never without its bar. */
    fun target(root: LayoutCoordinates?, progress: Float, foot: Rect?): Rect? {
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
