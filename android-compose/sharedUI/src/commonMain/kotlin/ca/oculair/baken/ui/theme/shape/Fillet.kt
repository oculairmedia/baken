package ca.oculair.baken.ui.theme.shape

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp

/** A quarter circle's control points, as a share of its radius. */
private const val CIRCLE_HANDLE = 0.5523f

/**
 * Runs a surface that stands on another of the same [color] out into it: a concave curve of [radius] at each side of its
 * foot, drawn beside the surface's own bounds. The inner counterpart of a rounded corner.
 */
internal fun Modifier.footFillets(radius: Dp, color: Color): Modifier = drawWithCache {
    val feet = filletPath(size, radius.toPx())
    onDrawBehind { drawPath(feet, color) }
}

private fun filletPath(size: Size, radius: Float): Path = Path().apply {
    for ((side, out) in listOf(0f to -1f, size.width to 1f)) {
        moveTo(side, size.height)
        lineTo(side + out * radius, size.height)
        cubicTo(
            side + out * radius * (1 - CIRCLE_HANDLE), size.height,
            side, size.height - radius * (1 - CIRCLE_HANDLE),
            side, size.height - radius,
        )
        close()
    }
}
