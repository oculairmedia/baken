@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.text

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.components.LettaPopupMenu
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.ui.host.PointerTooltip
import kotlin.test.Test

/**
 * letta-mobile-m8qa2: a popup, menu or tooltip is a layout root of its own. Composed inside a
 * SelectionContainer, its text used to register with that container, and the next mouse press on
 * the container's text sorted texts from two roots and threw "layouts are not part of the same
 * hierarchy", which quit the desktop app. The shared containers keep their text out of the outer
 * container ([SeparateRootSelection]), so the press selects and nothing throws.
 */
class SeparateRootSelectionTest {
    @Test
    fun aTooltipShownInsideASelectionContainerLeavesAMouseDragOnItsTextAlone() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        mainClock.autoAdvance = false
        setContent {
            InSelectionContainer {
                PointerTooltip("Copy reply") { Box(Modifier.size(40.dp).testTag(CONTROL)) }
            }
        }
        onNodeWithTag(CONTROL).performMouseInput { moveTo(Offset(10f, 10f)) }
        mainClock.advanceTimeBy(TOOLTIP_SHOWN_MILLIS)
        onNodeWithText("Copy reply").assertExists()
        dragAcrossTheOuterText()
    }

    @Test
    fun aMenuOpenInsideASelectionContainerLeavesAMouseDragOnItsTextAlone() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        setContent {
            InSelectionContainer {
                LettaPopupMenu(expanded = true, onDismiss = {}, items = listOf(LettaMenuItem("Open in new tab") {}))
            }
        }
        onNodeWithText("Open in new tab").assertExists()
        routePressesLikeTheDesktopWindow()
        dragAcrossTheOuterText()
    }

    /**
     * Control: in the test scene's own routing a focusable Material menu takes the press outside it,
     * so the container never sees it. This is why the crash needs the desktop window's routing.
     */
    @Test
    fun aFocusableMenuInTheTestScenesRoutingTakesThePressItself() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        setContent {
            InSelectionContainer {
                DropdownMenu(expanded = true, onDismissRequest = {}) { Text("Menu item") }
            }
        }
        dragAcrossTheOuterText()
    }

    @Composable
    private fun InSelectionContainer(popup: @Composable () -> Unit) {
        MaterialTheme {
            SelectionContainer {
                Column(Modifier.width(300.dp)) {
                    Text("Outer selectable words to drag across", Modifier.testTag(OUTER))
                    popup()
                }
            }
        }
    }

    private fun DesktopComposeUiTest.dragAcrossTheOuterText() {
        onNodeWithTag(OUTER).performMouseInput {
            moveTo(Offset(5f, 5f))
            press()
            moveBy(Offset(DRAG_PX, 0f))
            release()
        }
        mainClock.advanceTimeBy(FRAME_MILLIS)
        waitForIdle()
    }

    private companion object {
        const val WIDTH = 400
        const val HEIGHT = 300
        const val OUTER = "outer-text"
        const val CONTROL = "tooltip-control"
        const val TOOLTIP_SHOWN_MILLIS = 300L
        const val FRAME_MILLIS = 16L
        const val DRAG_PX = 60f
    }
}
