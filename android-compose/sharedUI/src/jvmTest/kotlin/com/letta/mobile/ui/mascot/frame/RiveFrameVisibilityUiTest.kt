@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.mascot.frame

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A live surface's visibility ([reportsVisibility]) is its bounds in the window after every
 * clipping ancestor, so a surface a scroll container or a clipped panel hides entirely reads as out
 * of sight - and the frame loop parks on exactly that signal, asking for no frame until it is back
 * (RiveFramePacingTest.aSurfaceOutOfSightAsksForNoFrameUntilItIsBack).
 *
 * Asserted on layout alone, so it does not depend on the test frame clock.
 */
class RiveFrameVisibilityUiTest {
    /**
     * A [TILE] that clips (or not) and a surface placed wholly beside it, all inside an area large
     * enough that the window itself never hides the surface.
     */
    private fun ComposeUiTest.showBesideTile(visible: MutableState<Boolean>, clipped: Boolean) {
        setContent {
            Box(Modifier.requiredSize(TILE * AREA_TILES)) {
                Box(Modifier.requiredSize(TILE).then(if (clipped) Modifier.clipToBounds() else Modifier)) {
                    Box(Modifier.requiredSize(TILE).offset(x = TILE * 2).reportsVisibility(visible))
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun aFullyClippedSurfaceReadsAsOutOfSight() = runComposeUiTest {
        val visible = mutableStateOf(true)
        showBesideTile(visible, clipped = true)
        assertFalse(visible.value, "a surface its clipping ancestor hides entirely is out of sight, so it draws nothing")
    }

    @Test
    fun theSameSurfaceUnclippedReadsAsInSight() = runComposeUiTest {
        val visible = mutableStateOf(false)
        showBesideTile(visible, clipped = false)
        assertTrue(visible.value, "with nothing clipping it, the same placement is in sight")
    }

    private companion object {
        val TILE: Dp = 40.dp
        const val AREA_TILES = 4
    }
}
