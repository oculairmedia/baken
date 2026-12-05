package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.ui.geometry.Offset
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The cast's organic shape: a sunflower (Vogel) spiral folded into the quarter above and right of
 * the corner. Each rank steps round by the golden angle and out by the square root of its rank, so the
 * crew packs evenly with no rows or columns, the busiest at the corner and each next one a little
 * further out. It is a closed form (no relaxation passes), deterministic, and cached per cast size.
 */
internal class SpiralCluster {
    private var size = -1
    private var unit: List<Offset> = emptyList()

    /** Where each rank (busiest first) wants its centre, from the corner, neighbours about [spacing] apart. */
    fun spots(count: Int, spacing: Float): List<Offset> {
        if (count != size) {
            size = count
            unit = List(count) { rank -> spot(rank) }
        }
        return unit.map { it * spacing }
    }

    /** Rank [rank]'s spot for unit spacing: up and to the right of the corner, y pointing down. */
    private fun spot(rank: Int): Offset {
        val radius = RADIUS_STEP * sqrt(rank.toFloat())
        val turn = (rank * GOLDEN_TURN) % 1f
        val angle = turn * QUARTER
        return Offset(radius * cos(angle), -radius * sin(angle))
    }

    private companion object {
        /** The golden angle as a share of a turn: no two ranks line up. */
        const val GOLDEN_TURN = 0.381966f
        const val QUARTER = 1.5707964f

        /** A quarter disc holds a rank per this step squared, so neighbours land about one unit apart. */
        const val RADIUS_STEP = 1.128f
    }
}
