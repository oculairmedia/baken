@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.components.foundation

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The shared slider is slim and tick-free, and still snaps to its steps and reports its value. */
class LettaSliderUiTest {
    private fun slider(steps: Int, body: androidx.compose.ui.test.ComposeUiTest.(finished: () -> Int) -> Unit) =
        runDesktopComposeUiTest(width = 400, height = 120) {
            var finished = 0
            setFoundationContent(width = 400.dp) {
                var value by remember { mutableStateOf(0f) }
                LettaSlider(
                    value = value,
                    onValueChange = { value = it },
                    onValueChangeFinished = { finished++ },
                    valueRange = 0f..10f,
                    steps = steps,
                    modifier = Modifier.fillMaxWidth().testTag("slider"),
                )
            }
            waitForIdle()
            body { finished }
        }

    @Test
    fun stepsStillSnapAndTheValueIsReported() = slider(steps = 9) {
        onNodeWithTag("slider").performSemanticsAction(SemanticsActions.SetProgress) { it(3.4f) }
        waitForIdle()
        val info = onNodeWithTag("slider").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(3f, info.current, absoluteTolerance = 0.01f)
        assertEquals(9, info.steps)
    }

    @Test
    fun noTickIsDrawnAndTheTrackIsSlim() = slider(steps = 9) {
        val image = onNodeWithTag("slider").captureToImage().toAwtImage()
        val background = image.getRGB(0, 0)
        // Tallest run of non-background pixels in any column: the track, or the thumb where it sits.
        // The thumb sits at the start, so the columns past it see the track and any ticks only.
        val farColumns = (image.width / 4 until image.width - 16)
        val tallest = farColumns.maxOf { x ->
            val rows = (0 until image.height).filter { y -> image.getRGB(x, y) != background }
            if (rows.isEmpty()) 0 else rows.max() - rows.min() + 1
        }
        assertTrue(tallest in 1..SLIM_TRACK_PX, "the track was $tallest px tall: thick or ticked")
    }

    private companion object {
        /** 4 dp track at the test's density of 1, with a pixel of anti-aliasing. */
        const val SLIM_TRACK_PX = 5
    }
}
