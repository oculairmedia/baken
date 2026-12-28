package ca.oculair.baken.ui.theme.shape

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.sqrt

/**
 * How far content has to stay from the side of a rounded surface so that its corner keeps [gap] to the curve.
 *
 * [across] is the content's distance from the top (or bottom) edge. A fixed side padding only holds for small corners:
 * near a large one the edge is still curving in at the content's height, so the content looks pushed into the corner.
 * Once the content starts below the curve this is [gap] itself, so one call serves every radius.
 */
internal fun cornerInset(radius: Dp, across: Dp, gap: Dp): Dp {
    if (across >= radius || gap >= radius) return gap
    val reach = (radius - gap).value
    val rise = (radius - across).value
    val run = reach * reach - rise * rise
    return if (run <= 0f) radius else maxOf(gap, radius - sqrt(run).dp)
}
