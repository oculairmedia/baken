package ca.oculair.baken.ui.theme.shape

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SquircleTilesTest {
    @Test
    fun theTilesCoverTheWholeShapeOnce() {
        for ((size, head, foot) in cases) {
            val tiles = squircleTiles(squircleCorners(size, head, foot)).let { it.curves + it.body }
            val covered = tiles.sumOf { (it.width * it.height).toDouble() }
            assertEquals((size.width * size.height).toDouble(), covered, 0.5, "area of $size $head $foot")
            for ((i, a) in tiles.withIndex()) {
                for (b in tiles.drop(i + 1)) assertFalse(a.overlaps(b), "$a and $b overlap in $size $head $foot")
            }
        }
    }

    @Test
    fun aWideBarNeedsItsPathOnlyInTheCorners() {
        val floating = squircleTiles(squircleCorners(Size(900f, 72f), 28f, 28f)).curves
        assertEquals(listOf(36f, 36f, 36f, 36f), floating.map(Rect::width))
        assertEquals(2, squircleTiles(squircleCorners(Size(900f, 72f), 28f, 0f)).curves.size)
    }

    private val cases = listOf(
        Triple(Size(900f, 72f), 28f, 28f),
        Triple(Size(900f, 72f), 28f, 0f),
        Triple(Size(900f, 73f), 28f, 11.5f),
        Triple(Size(901f, 340f), 42f, 42f),
        Triple(Size(80f, 80f), 40f, 40f),
        Triple(Size(120f, 81f), 40.5f, 40.5f),
    )
}
