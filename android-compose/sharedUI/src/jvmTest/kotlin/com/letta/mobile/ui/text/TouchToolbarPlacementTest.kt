@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.text

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The touch selection bar is drawn inside the window. On the desktop a popup is a native window of
 * its own, and moving one on every selection update while a finger dragged made the bar flicker.
 */
class TouchToolbarPlacementTest {

    @Test
    fun theBarOpensNoPopupWindow() = runComposeUiTest {
        val toolbar = TouchTextToolbar()
        toolbar.showMenu(
            Rect(100f, 200f, 220f, 230f),
            onCopyRequested = {},
            onPasteRequested = {},
            onCutRequested = null,
            onSelectAllRequested = null,
        )
        setContent { MaterialTheme { Box(Modifier.size(600.dp, 400.dp)) { TouchTextToolbarHost(toolbar) } } }
        onNodeWithText("Copy").assertExists()
        assertEquals(1, onAllNodes(isRoot()).fetchSemanticsNodes().size, "the bar opened a popup window")
    }

    @Test
    fun theBarStaysInsideTheWindowAndOffTheSelection() = runBlocking<Unit> {
        checkAll(
            PropTestConfig(iterations = 500, seed = 41_207L),
            Arb.int(200, 2400), Arb.int(150, 1600), // host
            Arb.int(40, 600), Arb.int(20, 80), // bar
            Arb.int(-100, 2500), Arb.int(-100, 1700), Arb.int(1, 400), Arb.int(1, 120), // selection
        ) { width, height, barWidth, barHeight, left, top, selectionWidth, selectionHeight ->
            val space = IntSize(width, height)
            val bar = IntSize(barWidth.coerceAtMost(width), barHeight.coerceAtMost(height))
            val selection = Rect(left.toFloat(), top.toFloat(), (left + selectionWidth).toFloat(), (top + selectionHeight).toFloat())
            val at = toolbarPosition(selection, GAP, space, bar)
            assertTrue(at.x in 0..(width - bar.width) && at.y in 0..(height - bar.height), "bar at $at left $space for $bar")
            val placedAbove = selection.top - GAP - bar.height >= 0 && selection.top - GAP <= height
            if (placedAbove) assertTrue(at.y + bar.height <= selection.top - GAP + 1, "bar at $at covers $selection")
        }
    }

    private companion object {
        const val GAP = 24
    }
}
