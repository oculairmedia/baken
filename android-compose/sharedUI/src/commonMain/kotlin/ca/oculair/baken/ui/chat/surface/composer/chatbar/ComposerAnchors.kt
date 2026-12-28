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
    var mini by mutableStateOf<T?>(null)

    /** How much of the dock's panel is there: it fades away as the dock folds to its bar alone. */
    var panel by mutableStateOf<() -> Float>({ 1f })

    var card by mutableStateOf<LayoutCoordinates?>(null)
    var cardRect by mutableStateOf(androidx.compose.ui.unit.IntRect.Zero)
    var pop by mutableStateOf<CardPop?>(null)

    fun scaleAt(page: Float) = androidx.compose.ui.util.lerp(pop?.scale?.invoke() ?: 1f, 1f, page)
    fun opacityAt(page: Float) = androidx.compose.ui.util.lerp(pop?.opacity?.invoke() ?: 1f, 1f, page)

    fun cardBounds(root: LayoutCoordinates?): Rect? {
        val motion = pop ?: return null
        val area = root.bounds(card) ?: return null
        val rect = cardRect
        val start = area.topLeft + Offset(rect.left.toFloat(), rect.top.toFloat())
        val end = area.topLeft + Offset(rect.right.toFloat(), rect.bottom.toFloat())
        return motion.transform(Rect(start, end))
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

    /** The page reserves space for the bar, but the keyboard foot determines its destination. */
    fun target(root: LayoutCoordinates?, progress: Float, foot: Rect?): Rect? {
        // Read so that a card growing by its scale alone places the bar again.
        val from = cardBounds(root) ?: root.bounds(dock)
        // The growing page can be shorter than the draft. Its spacer changes size before
        // its parent moves; combining the two would overshoot the foot on short screens.
        return track.place(from, foot, progress) ?: foot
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

/** The same transition samples drive the card layer and the travelling bar's placement. */
internal class CardPop(
    val scale: () -> Float,
    val opacity: () -> Float,
    val pivot: androidx.compose.ui.graphics.TransformOrigin,
) {
    fun transform(rect: Rect): Rect {
        val origin = rect.topLeft + Offset(rect.width * pivot.pivotFractionX, rect.height * pivot.pivotFractionY)
        return lerp(Rect(origin, origin), rect, scale())
    }
}

internal class CardClip(private val height: Float) : androidx.compose.ui.graphics.Shape {
    override fun createOutline(
        size: androidx.compose.ui.geometry.Size,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        density: androidx.compose.ui.unit.Density,
    ) = androidx.compose.ui.graphics.Outline.Rectangle(Rect(0f, (size.height - height).coerceAtLeast(0f), size.width, size.height))
}

internal class PresentedFraction(var value: Float)
