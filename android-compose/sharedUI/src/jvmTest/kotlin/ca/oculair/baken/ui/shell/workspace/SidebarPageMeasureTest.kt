@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SidebarPageMeasureTest {
    @Test
    fun pageMeasuresOncePerSidebarToggle() = runComposeUiTest {
        val visible = mutableStateOf(false)
        val widths = mutableListOf<Int>()
        setContent {
            Fixture(visible.value, false, Modifier.layout { measurable, constraints ->
                widths.add(constraints.maxWidth)
                val child = measurable.measure(constraints)
                layout(child.width, child.height) { child.placeRelative(0, 0) }
            })
        }
        val full = runOnIdle {
            val initial = widths.last()
            widths.clear()
            visible.value = true
            initial
        }
        val opening = runOnIdle {
            val measured = widths.toList()
            widths.clear()
            visible.value = false
            measured
        }
        val closing = runOnIdle { widths.toList() }
        assertEquals(listOf(1, 1), listOf(opening.size, closing.size), "open=$opening close=$closing")
        assertEquals(full, closing.single())
        assertEquals(with(density) { 100.dp.roundToPx() }, full - opening.single())
    }

    @Composable
    private fun Fixture(visible: Boolean, reduced: Boolean, probe: Modifier = Modifier) {
        Box(Modifier.size(300.dp)) {
            SidebarPageLayout(
                visible = visible,
                reducedMotion = reduced,
                panelWidth = with(LocalDensity.current) { 100.dp.roundToPx() },
                sidebar = { Box(Modifier.size(100.dp).testTag("panel")) },
            ) {
                Box(Modifier.weight(1f).then(probe).fillMaxSize().testTag("page"))
            }
        }
    }

    private fun ComposeUiTest.checkBounds(open: Boolean) {
        val page = onNodeWithTag("page").getUnclippedBoundsInRoot()
        assertEquals(300.dp, page.right)
        assertEquals(if (open) 100.dp else 0.dp, page.left)
        if (open) {
            val panel = onNodeWithTag("panel").getUnclippedBoundsInRoot()
            assertEquals(0.dp, panel.left)
            assertEquals(panel.right, page.left)
        } else {
            onNodeWithTag("panel").assertDoesNotExist()
        }
    }

    @Test
    fun pageAndPanelMeetAtRest() = runComposeUiTest {
        val visible = mutableStateOf(false)
        setContent { Fixture(visible.value, false) }
        runOnIdle { visible.value = true }
        checkBounds(true)
        runOnIdle { visible.value = false }
        checkBounds(false)
    }

    @Test
    fun reducedMotionSettlesWithoutSpringFrames() = runComposeUiTest {
        val visible = mutableStateOf(false)
        setContent { Fixture(visible.value, true) }
        mainClock.autoAdvance = false
        runOnIdle { visible.value = true }
        mainClock.advanceTimeByFrame()
        checkBounds(true)
        runOnIdle { visible.value = false }
        mainClock.advanceTimeBy(48)
        checkBounds(false)
    }

    @Test
    fun reversingDuringEntryReturnsToFullWidth() = runComposeUiTest {
        val visible = mutableStateOf(false)
        setContent { Fixture(visible.value, false) }
        mainClock.autoAdvance = false
        runOnIdle { visible.value = true }
        mainClock.advanceTimeBy(80)
        val entering = onNodeWithTag("page").getUnclippedBoundsInRoot()
        assertTrue(entering.left > 0.dp && entering.left < 100.dp)
        assertEquals(200.dp, entering.right - entering.left)
        runOnIdle { visible.value = false }
        mainClock.advanceTimeByFrame()
        val reversing = onNodeWithTag("page").getUnclippedBoundsInRoot()
        assertTrue(reversing.left > 0.dp && reversing.left < 100.dp)
        assertEquals(300.dp, reversing.right - reversing.left)
        mainClock.autoAdvance = true
        checkBounds(false)
    }
}
