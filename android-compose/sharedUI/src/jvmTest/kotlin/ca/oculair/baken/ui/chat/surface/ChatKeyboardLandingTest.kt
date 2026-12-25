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
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.geometry.Rect
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import ca.oculair.baken.ui.chat.surface.timeline.ChatTimelineTags
import ca.oculair.baken.data.model.UiMessage
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.flow.MutableStateFlow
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

    @Test fun dragWhileKeyboardUp() = exercise(rest = Rest.Drag)
    @Test fun sendWhileKeyboardUp() = exercise(rest = Rest.Send)

    private enum class Rest { Keyboard, Drag, Send }

    private fun exercise(card: Boolean = false, reduced: Boolean = false, text: String = "", rest: Rest = Rest.Keyboard) =
        runDesktopComposeUiTest(width = 390, height = 844) {
            val port = showChat(card, reduced, text, rest)
            val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR)
            val panel = if (card) onNodeWithTag(BUBBLE_CARD_TAG) else bar
            val restingBar = bar.fetchSemanticsNode().boundsInRoot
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
            startRest(rest, port, if (card) ComposerTestTags.DOCKED_INPUT else ComposerTestTags.INPUT)
            repeat(6) { assertEquals(open, step(300, 300)) }
            var previous = open
            for (height in listOf(280, 230, 160, 90, 40, 10, 0)) {
                val bounds = step(height, 0)
                val fraction = if (reduced && height > 0) 1f else height / 300f
                val expected = restingBar.height + (open.height - restingBar.height) * fraction
                assertTrue(abs(bounds.height - expected) <= 1f, "$height: $bounds expected $expected")
                if (card) {
                    val reserved = onNodeWithTag("composer-dock-anchor").fetchSemanticsNode().size.height
                    val live = onNodeWithTag("composer-live-stack").fetchSemanticsNode().size.height
                    assertEquals(live, reserved, "reservation at $height")
                    val natural = restingPanel.height + bounds.height - restingBar.height
                    assertEquals(natural, panel.fetchSemanticsNode().boundsInRoot.height, "panel at $height")
                } else assertTrue(bounds.top > previous.top)
                previous = bounds
            }
            repeat(31) {
                assertEquals(restingBar, bar.fetchSemanticsNode().boundsInRoot)
                assertEquals(restingPanel, panel.fetchSemanticsNode().boundsInRoot)
                mainClock.advanceTimeByFrame()
            }
        }

    private fun ComposeUiTest.showChat(card: Boolean, reduced: Boolean, text: String, rest: Rest): ChatSurfaceUiTest.TestPort {
        val history = List(if (rest == Rest.Drag) 30 else 0) {
            UiMessage(id = "m$it", role = "user", content = "message $it", timestamp = "2026-09-30T18:02:00Z")
        }
        val ready = ChatUiState(
            conversationState = ConversationState.Ready("conv"), isLoadingMessages = false, messages = history.toPersistentList(),
        )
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
        return port
    }

    private fun ComposeUiTest.startRest(rest: Rest, port: ChatSurfaceUiTest.TestPort, tag: String) {
        when (rest) {
            Rest.Drag -> {
                onNodeWithTag(ChatTimelineTags.LIST).performTouchInput { swipeDown() }
                mainClock.advanceTimeByFrame()
                onNodeWithTag(tag).assertIsNotFocused()
            }
            Rest.Send -> {
                val composer = port.composer as MutableStateFlow<ChatComposerUiState>
                runOnIdle { composer.value = composer.value.copy(text = "draft") }
                mainClock.advanceTimeBy(300)
                onNodeWithTag(ComposerTestTags.SEND).performClick()
                runOnIdle { composer.value = composer.value.copy(text = "") }
            }
            Rest.Keyboard -> Unit
        }
    }
}
