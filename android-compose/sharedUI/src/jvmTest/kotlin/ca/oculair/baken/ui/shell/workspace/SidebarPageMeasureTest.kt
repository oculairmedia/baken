@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SidebarPageMeasureTest {
    /** Widths of the fixture in dp. */
    private class Widths(val viewport: Int = 300, val panel: Int = 100)

    @Test
    fun pageMeasuresOncePerSidebarToggle() = runComposeUiTest {
        val visible = mutableStateOf(false)
        val widths = mutableListOf<Int>()
        val probe = recordWidths(widths)
        setContent {
            Fixture(visible.value, false, probe)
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
    private fun Fixture(visible: Boolean, reduced: Boolean, probe: Modifier = Modifier, widths: Widths = Widths()) {
        Box(Modifier.size(widths.viewport.dp, 300.dp).testTag("viewport")) {
            SidebarPageLayout(
                visible = visible,
                reducedMotion = reduced,
                sidebar = { Box(Modifier.size(widths.panel.dp, 100.dp).testTag("panel")) },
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
        val widths = mutableListOf<Int>()
        val probe = recordWidths(widths)
        setContent { Fixture(visible.value, false, probe) }
        mainClock.autoAdvance = false
        runOnIdle { visible.value = true }
        mainClock.advanceTimeBy(80)
        val entering = onNodeWithTag("page").getUnclippedBoundsInRoot()
        assertTrue(entering.left > 0.dp && entering.left < 100.dp)
        assertEquals(300.dp, entering.right - entering.left)
        runOnIdle { visible.value = false }
        mainClock.advanceTimeByFrame()
        val reversing = onNodeWithTag("page").getUnclippedBoundsInRoot()
        assertTrue(reversing.left > 0.dp && reversing.left < 100.dp)
        assertEquals(300.dp, reversing.right - reversing.left)
        mainClock.autoAdvance = true
        checkBounds(false)
        assertEquals(1, widths.distinct().size, "an interrupted entry must never narrow the page")
    }

    private fun recordWidths(widths: MutableList<Int>) = Modifier.layout { measurable, constraints ->
        widths.add(constraints.maxWidth)
        val child = measurable.measure(constraints)
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }

    @Test
    fun reopeningDuringExitKeepsFullWidthUntilRest() = runComposeUiTest {
        val visible = mutableStateOf(true)
        val widths = mutableListOf<Int>()
        val probe = recordWidths(widths)
        setContent { Fixture(visible.value, false, probe) }
        checkBounds(true)
        mainClock.autoAdvance = false
        runOnIdle { visible.value = false }
        mainClock.advanceTimeBy(80)
        runOnIdle { visible.value = true }
        mainClock.advanceTimeByFrame()
        val page = onNodeWithTag("page").getUnclippedBoundsInRoot()
        assertEquals(300.dp, page.right - page.left)
        mainClock.autoAdvance = true
        checkBounds(true)
        assertEquals(listOf(200, 300, 200).map { with(density) { it.dp.roundToPx() } }, widths)
    }

    @Test
    fun measuredPanelDefinesFinalBoundsAtFractionalScales() {
        for (scale in listOf(1.25f, 1.5f, 1.75f)) {
            runDesktopComposeUiTest(width = 900, height = 700) {
                val width = mutableStateOf(300)
                val visible = mutableStateOf(true)
                val widths = mutableListOf<Int>()
                val probe = recordWidths(widths)
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(scale)) {
                        Fixture(visible.value, false, probe, Widths(width.value, panel = 101))
                    }
                }
                checkPixelEdges()
                assertEquals(listOf(with(Density(scale)) { 300.dp.roundToPx() - 101.dp.roundToPx() }), widths)
                runOnIdle { visible.value = false }
                waitForIdle()
                mainClock.autoAdvance = false
                runOnIdle { visible.value = true }
                mainClock.advanceTimeBy(80)
                runOnIdle { width.value = 340 }
                mainClock.advanceTimeByFrame()
                val clipped = onNodeWithTag("page").fetchSemanticsNode().boundsInRoot
                val viewport = onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
                assertTrue(clipped.left > viewport.left)
                assertEquals(viewport.right, clipped.right)
                mainClock.autoAdvance = true
                checkPixelEdges()
                runOnIdle { width.value = 320 }
                checkPixelEdges()
            }
        }
    }

    @Test
    fun clippedPageCannotReceiveTouchesBeyondViewport() = runDesktopComposeUiTest(width = 600, height = 500) {
        val visible = mutableStateOf(false)
        var clicks = 0
        setContent {
            Box(Modifier.fillMaxSize()) { Fixture(visible.value, false, Modifier.clickable { clicks++ }) }
        }
        mainClock.autoAdvance = false
        runOnIdle { visible.value = true }
        mainClock.advanceTimeBy(80)
        val viewport = onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
        val page = onNodeWithTag("page").fetchSemanticsNode().boundsInRoot
        assertTrue(page.left > viewport.left)
        onRoot().performTouchInput { click(Offset(viewport.right + 1f, viewport.center.y)) }
        runOnIdle { assertEquals(0, clicks) }
        onRoot().performTouchInput { click(page.center) }
        runOnIdle { assertEquals(1, clicks) }
        mainClock.autoAdvance = true
    }

    private fun ComposeUiTest.checkPixelEdges() {
        val page = onNodeWithTag("page").fetchSemanticsNode().boundsInRoot
        val panel = onNodeWithTag("panel").fetchSemanticsNode().boundsInRoot
        val viewport = onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
        assertEquals(panel.right, page.left)
        assertEquals(viewport.right, page.right)
        assertEquals(viewport.width - panel.width, onNodeWithTag("page").fetchSemanticsNode().size.width.toFloat())
    }
}
