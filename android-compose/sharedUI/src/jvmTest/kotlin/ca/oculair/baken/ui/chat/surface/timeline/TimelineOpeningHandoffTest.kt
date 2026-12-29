@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test

class TimelineOpeningHandoffTest {
    @Test
    fun visibleLoaderSurvivesFeedHandoff() = runComposeUiTest {
        assertContinuousHandoff("feed")
    }

    @Test
    fun visibleLoaderSurvivesPagingHandoff() = runComposeUiTest {
        assertContinuousHandoff("paging")
    }

    @Test
    fun handoffDoesNotRestartRevealDelay() = runComposeUiTest {
        val opening = mountOpening()
        mainClock.advanceTimeBy(144)
        opening.value = Opening("feed", loading = true)
        mainClock.advanceTimeBy(160)
        onNodeWithTag(ChatTimelineTags.SKELETON).assertExists()
    }

    /** From one chat to another whose id is only known a moment later. */
    @Test
    fun visibleLoaderSurvivesASwitchThroughAnUnknownChat() = runComposeUiTest {
        val opening = mountOpening(Opening("first", loading = false))
        mainClock.advanceTimeByFrame()
        opening.value = Opening(null, loading = true)
        mainClock.advanceTimeBy(400)
        onNodeWithTag(ChatTimelineTags.SKELETON).assertExists()
        opening.value = Opening("second", loading = true)
        repeat(25) {
            mainClock.advanceTimeByFrame()
            onNodeWithTag(ChatTimelineTags.SKELETON).assertExists()
        }
    }

    @Test
    fun cachedSecondChatBypassesFirstChatsMinimum() = runComposeUiTest {
        val opening = mountOpening(Opening("first", loading = true))
        mainClock.advanceTimeBy(320)
        onNodeWithTag(ChatTimelineTags.SKELETON).assertExists()
        opening.value = Opening("second", loading = false)
        mainClock.advanceTimeByFrame()
        onNodeWithText("second").assertExists()
        onNodeWithTag(ChatTimelineTags.SKELETON).assertDoesNotExist()
    }

    private fun ComposeUiTest.assertContinuousHandoff(target: String) {
        val opening = mountOpening()
        mainClock.advanceTimeBy(400)
        onNodeWithTag(ChatTimelineTags.SKELETON).assertExists()
        opening.value = Opening(target, loading = true)
        repeat(25) {
            mainClock.advanceTimeByFrame()
            onNodeWithTag(ChatTimelineTags.SKELETON).assertExists()
        }
        opening.value = Opening(target, loading = false)
        mainClock.advanceTimeByFrame()
        onNodeWithTag(ChatTimelineTags.SKELETON).assertDoesNotExist()
        onNodeWithText(target).assertExists()
    }

    private fun ComposeUiTest.mountOpening(initial: Opening = Opening(null, true)) = mutableStateOf(initial).also { opening ->
        mainClock.autoAdvance = false
        setContent {
            val phase = opening.value
            MaterialTheme {
                TimelineOpeningScope(phase.target) {
                    key(phase.target, phase.loading) {
                        TimelineOpeningPlaceholder(null, Modifier, loading = phase.loading) {
                            Text(checkNotNull(phase.target))
                        }
                    }
                }
            }
        }
    }

    private data class Opening(val target: String?, val loading: Boolean)
}
