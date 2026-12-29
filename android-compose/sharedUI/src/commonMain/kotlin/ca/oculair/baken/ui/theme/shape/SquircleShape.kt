package ca.oculair.baken.ui.theme.shape

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** A cheap clip outline with separate eased geometry for painting. */
internal interface CorneredShape : Shape {
    fun corners(size: Size, density: Density): RoundRect

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(corners(size, density))
}

/** A rounded rectangle whose corners ease into its sides instead of starting at once: a squircle. */
@Immutable
internal data class SquircleShape(private val corner: Dp) : CorneredShape {
    override fun corners(size: Size, density: Density): RoundRect =
        with(density) { squircleCorners(size, corner.toPx(), corner.toPx()) }
}

/** The corner of something [inset] inside a surface with corner [outer], so that both curves run side by side. */
internal fun nestedCorner(outer: Dp, inset: Dp): Dp = if (outer > inset) outer - inset else Dp.Hairline

internal fun squircleCorners(size: Size, head: Float, foot: Float): RoundRect {
    val limit = min(size.width, size.height) / 2f
    val top = CornerRadius(head.coerceIn(0f, limit))
    val bottom = CornerRadius(foot.coerceIn(0f, limit))
    return RoundRect(0f, 0f, size.width, size.height, top, top, bottom, bottom)
}

/** How much of a radius the sides give to ease into the corner; a corner with less room eases over what there is. */
internal const val SQUIRCLE_SMOOTHING: Float = 0.6f

internal fun squirclePath(rect: RoundRect): Path = Path().apply {
    val limit = min(rect.width, rect.height) / 2f
    moveTo(rect.left + rect.width / 2, rect.top)
    easedCorner(Offset(rect.right, rect.top), Offset(1f, 0f), rect.topRightCornerRadius.x, limit)
    easedCorner(Offset(rect.right, rect.bottom), Offset(0f, 1f), rect.bottomRightCornerRadius.x, limit)
    easedCorner(Offset(rect.left, rect.bottom), Offset(-1f, 0f), rect.bottomLeftCornerRadius.x, limit)
    easedCorner(Offset(rect.left, rect.top), Offset(0f, -1f), rect.topLeftCornerRadius.x, limit)
    close()
}

/** One clockwise corner at [tip], arriving along [heading]: a curve in, a shorter arc of [radius], and the curve mirrored out. */
private fun Path.easedCorner(tip: Offset, heading: Offset, radius: Float, limit: Float) {
    if (radius <= 0f) {
        lineTo(tip.x, tip.y)
        return
    }
    val smoothing = (limit / radius - 1f).coerceIn(0f, SQUIRCLE_SMOOTHING)
    val reach = radius * (1f + smoothing)
    val lean = (PI / 4 * smoothing).toFloat()
    val sweep = (PI / 2).toFloat() - 2 * lean
    val chord = sin(sweep / 2) * radius * sqrt(2f)
    val run = radius * tan(lean / 2) * cos(lean)
    val drop = run * tan(lean)
    val third = (reach - chord - run - drop) / 3
    val turn = Offset(-heading.y, heading.x)
    fun at(along: Float, across: Float): Offset = tip - heading * (reach - along) + turn * across
    fun curve(first: Offset, second: Offset, end: Offset) = cubicTo(first.x, first.y, second.x, second.y, end.x, end.y)
    val arcAt = 3 * third + run
    val handle = 4f / 3f * tan(sweep / 4) * radius
    val start = at(0f, 0f)
    lineTo(start.x, start.y)
    curve(at(2 * third, 0f), at(3 * third, 0f), at(arcAt, drop))
    curve(
        at(arcAt + handle * cos(lean), drop + handle * sin(lean)),
        at(reach - drop - handle * sin(lean), reach - arcAt - handle * cos(lean)),
        at(reach - drop, reach - arcAt),
    )
    curve(at(reach, reach - 3 * third), at(reach, reach - 2 * third), at(reach, reach))
}

/** Paint the eased outline without clipping the content to it. */
internal fun Modifier.squircleFill(shape: CorneredShape, color: () -> Color, alpha: () -> Float = { 1f }): Modifier =
    drawWithCache {
        val path = squirclePath(shape.corners(size, this))
        onDrawBehind { drawPath(path, color(), alpha = alpha()) }
    }
