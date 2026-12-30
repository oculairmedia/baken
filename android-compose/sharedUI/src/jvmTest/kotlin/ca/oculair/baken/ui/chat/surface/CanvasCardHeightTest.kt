@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.ui.chat.surface.recents.RecentInteractionsActions
import ca.oculair.baken.ui.chat.surface.recents.RecentInteractionsContent
import ca.oculair.baken.ui.shell.sidebar.ShellConversationRowModel
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CanvasCardHeightTest {
    private val state = CanvasBubbleState(expanded = true)
    private val lift = mutableStateOf(0.dp)
    private var lines by mutableStateOf(1)

    private fun ComposeUiTest.open(reduced: Boolean = false) {
        val anchor = BubbleAnchor(HeadLane(390f, 844f), false) { Offset(12f, 700f) }
        val rows = List(5) { ShellConversationRowModel("id$it", "Thread $it", "", "now") }
        val recent = RecentInteractionsContent(null, "Agent", rows)
        val bubble = TouchBubble(
            state = state,
            exchange = { Text(List(lines) { "Reply line" }.joinToString("\n"), modifier = it) },
            composer = {
                Box(Modifier.fillMaxWidth().height(80.dp + lift.value / 10f).testTag("bar"))
            },
            recents = BubbleRecents(state, recent, RecentInteractionsActions({}, {})),
            stop = ChatStop.Hidden,
        )
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalChatKeyboardLift provides lift, LocalReducedMotion provides reduced) {
                    BubbleCardLayer(bubble, "Agent", anchor)
                }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
    }

    private fun ComposeUiTest.height() = onNodeWithTag(BUBBLE_CARD_TAG).fetchSemanticsNode().size.height

    private fun ComposeUiTest.checkGrowth(reduced: Boolean, grow: () -> Unit) {
        val start = height()
        runOnIdle { grow() }
        val frames = List(30) { mainClock.advanceTimeByFrame(); height() }
        val distance = frames.last() - start
        assertTrue(distance > 0, frames.toString())
        if (reduced) {
            assertEquals(frames.last(), frames.first())
        } else {
            val steps = (listOf(start) + frames).zipWithNext { a, b -> b - a }
            assertTrue(steps.count { it > 0 } >= 3 && steps.all { it in 0..distance / 2 }, frames.toString())
        }
    }

    @Test fun replyGrowsSmoothly() = runDesktopComposeUiTest(width = 390, height = 844) {
        open()
        checkGrowth(false) { lines = 7 }
    }

    @Test fun recentsGrowSmoothly() = runDesktopComposeUiTest(width = 390, height = 844) {
        open()
        checkGrowth(false) { state.toggleRecents() }
    }

    @Test fun reducedMotionSnaps() = runDesktopComposeUiTest(width = 390, height = 844) {
        open(reduced = true)
        checkGrowth(true) { lines = 4 }
        checkGrowth(true) { state.toggleRecents() }
    }

    @Test fun replyGrowsAsKeyboardCloses() = runDesktopComposeUiTest(width = 390, height = 844) {
        lines = 16
        open()
        val natural = height()
        runOnIdle { lines = 7; lift.value = 500.dp }
        mainClock.advanceTimeBy(600)
        runOnIdle { lines = 16 }
        for (ime in (500 downTo 0 step 25).toList() + List(20) { 0 }) {
            runOnIdle { lift.value = ime.dp }
            mainClock.advanceTimeByFrame()
            val card = onNodeWithTag(BUBBLE_CARD_TAG).fetchSemanticsNode().boundsInRoot
            val bar = onNodeWithTag("bar").fetchSemanticsNode().boundsInRoot
            assertEquals(card.bottom, bar.bottom)
            assertTrue(bar.top >= card.top)
        }
        assertEquals(natural, height())
    }
}
