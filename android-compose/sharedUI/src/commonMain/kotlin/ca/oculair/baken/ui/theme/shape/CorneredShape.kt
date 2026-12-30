package ca.oculair.baken.ui.theme.shape

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.min

/** A rounded rectangle that tells its corners, for effects that follow them (the border beam). */
internal interface CorneredShape : Shape {
    fun corners(size: Size, density: Density): RoundRect

    /** Never a path: clipping the chat bar to one drops frames while the list behind it scrolls. */
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(corners(size, density))
}

/** The same corner all round, at most a half circle. */
@Immutable
internal data class EvenCornerShape(private val corner: Dp) : CorneredShape {
    override fun corners(size: Size, density: Density): RoundRect =
        with(density) { barCorners(size, corner.toPx(), corner.toPx()) }
}

/** The corner of something [inset] inside a surface with corner [outer], so that both curves run side by side. */
internal fun nestedCorner(outer: Dp, inset: Dp): Dp = if (outer > inset) outer - inset else Dp.Hairline

internal fun barCorners(size: Size, head: Float, foot: Float): RoundRect {
    val limit = min(size.width, size.height) / 2f
    val top = CornerRadius(head.coerceIn(0f, limit))
    val bottom = CornerRadius(foot.coerceIn(0f, limit))
    return RoundRect(0f, 0f, size.width, size.height, top, top, bottom, bottom)
}
