package ca.oculair.baken.ui.theme.shape

import androidx.compose.ui.unit.dp
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CornerInsetTest {
    @Test
    fun belowTheCurveOnlyTheGapCounts() {
        assertEquals(12.dp, cornerInset(radius = 24.dp, across = 24.dp, gap = 12.dp))
        assertEquals(12.dp, cornerInset(radius = 8.dp, across = 2.dp, gap = 12.dp))
        assertEquals(12.dp, cornerInset(radius = 0.dp, across = 0.dp, gap = 12.dp))
    }

    @Test
    fun besideTheCurveTheContentsCornerKeepsTheGap() {
        for (radius in 14..48 step 2) for (across in 0..radius step 2) {
            val inset = cornerInset(radius.dp, across.dp, 8.dp).value
            val gap = if (inset >= radius) across.toFloat() else {
                radius - sqrt((radius - inset) * (radius - inset) + (radius - across).toFloat() * (radius - across))
            }
            val clear = gap >= 8f - 0.01f || inset == radius.toFloat()
            assertTrue(inset >= 8f && clear, "radius $radius, across $across: inset $inset, gap $gap")
        }
    }

    @Test
    fun aLargerRadiusNeverNeedsLess() {
        val insets = (12..48 step 4).map { cornerInset(it.dp, across = 12.dp, gap = 8.dp) }
        assertEquals(insets.sorted(), insets)
    }
}
