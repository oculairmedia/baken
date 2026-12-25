@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.geometry.Rect
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.composer.ComposerTestTags
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ImeEndpoints
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalImeEndpoints

class ChatKeyboardLandingTest {
    private var current by mutableStateOf(0)
    private var target by mutableStateOf(300)

    @Test fun fullChat() = exercise()
    @Test fun canvasCard() = exercise(card = true)
    @Test fun reducedMotion() = exercise(reduced = true)
    @Test fun keepsDraft() = exercise(text = "draft")

    private fun exercise(card: Boolean = false, reduced: Boolean = false, text: String = "") =
        runDesktopComposeUiTest(width = 390, height = 844) {
            val ready = ChatUiState(conversationState = ConversationState.Ready("conv"), isLoadingMessages = false)
            val port = ChatSurfaceUiTest.TestPort(ready, ChatComposerUiState(text = text, canSend = true))
            setContent {
                ProvideLettaHost(LettaHost.Touch) {
                    CompositionLocalProvider(
                        LocalReducedMotion provides reduced,
                        LocalChatSurfaceImeInsets provides WindowInsets(bottom = current.dp),
                        LocalImeEndpoints provides ImeEndpoints(WindowInsets(bottom = 300.dp), WindowInsets(bottom = target.dp)),
                    ) {
                        MaterialTheme {
                            ChatSurface(
                                port, if (card) ChatSurfacePresentation.CanvasFirst else ChatSurfacePresentation.ChatFirst,
                                {}, ChatSurfaceHost(), canvas = { Box(Modifier.fillMaxSize()) },
                            )
                        }
                    }
                }
            }
            if (card) onNodeWithTag(TOUCH_HEAD_TAG).performClick()
            val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR)
            val panel = if (card) onNodeWithTag(BUBBLE_CARD_TAG) else bar
            val rest = bar.fetchSemanticsNode().boundsInRoot
            val restingPanel = panel.fetchSemanticsNode().boundsInRoot
            val input = onNodeWithTag(if (card) ComposerTestTags.DOCKED_INPUT else ComposerTestTags.INPUT)
            input.performClick()
            runOnIdle { current = 300 }
            waitForIdle()
            mainClock.autoAdvance = false
            fun step(height: Int, end: Int): Rect {
                runOnIdle { current = height; target = end }
                mainClock.advanceTimeByFrame()
                return bar.fetchSemanticsNode().boundsInRoot
            }
            val open = step(300, 300)
            assertEquals(open.height, step(260, 260).height)
            step(300, 300)
            step(160, 0)
            assertEquals(open, step(300, 300))
            input.assertIsFocused()
            var previous = open
            for (height in listOf(280, 230, 160, 90, 40, 10, 0)) {
                val bounds = step(height, 0)
                val fraction = if (reduced && height > 0) 1f else height / 300f
                val expected = rest.height + (open.height - rest.height) * fraction
                assertTrue(abs(bounds.height - expected) <= 1f, "$height: $bounds expected $expected")
                if (!card) assertTrue(bounds.top > previous.top)
                previous = bounds
            }
            repeat(31) {
                assertEquals(rest, bar.fetchSemanticsNode().boundsInRoot)
                assertEquals(restingPanel, panel.fetchSemanticsNode().boundsInRoot)
                mainClock.advanceTimeByFrame()
            }
        }
}
