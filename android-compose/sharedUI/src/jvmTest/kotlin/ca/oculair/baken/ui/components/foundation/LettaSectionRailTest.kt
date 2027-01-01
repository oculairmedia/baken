@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.components.foundation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.icons.LettaIcons
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class LettaSectionRailTest {
    @Test
    fun hoverAndSelectionStayInsideTheSameRoundedOutline() = runComposeUiTest {
        setContent {
            MaterialTheme {
                var accounts by remember { mutableStateOf(false) }
                LettaSectionRail(Modifier.width(220.dp).background(MaterialTheme.colorScheme.surface)) {
                    LettaSectionTab(LettaSectionTabSpec("Backend", LettaIcons.Server), !accounts, { accounts = false })
                    LettaSectionTab(LettaSectionTabSpec("Accounts"), accounts, { accounts = true })
                }
            }
        }
        val row = onNodeWithText("Accounts").assertIsNotSelected()
        val idle = row.captureToImage().toPixelMap()
        val x = idle.width * 3 / 4
        val y = idle.height / 2
        row.performMouseInput { moveTo(center) }
        mainClock.advanceTimeBy(300)
        val hover = row.captureToImage().toPixelMap()
        assertNotEquals(idle[x, y], hover[x, y])
        assertEquals(idle[0, 0], hover[0, 0])
        row.assertIsNotSelected().performMouseInput { exit() }
        mainClock.advanceTimeBy(300)
        assertEquals(idle[x, y], row.captureToImage().toPixelMap()[x, y])
        row.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        val selected = row.assertIsSelected().captureToImage().toPixelMap()
        assertNotEquals(idle[x, y], selected[x, y])
        assertEquals(idle[0, 0], selected[0, 0])
        onNodeWithText("Backend").assertIsNotSelected().performClick().assertIsSelected()
        row.assertIsNotSelected()
    }
}
