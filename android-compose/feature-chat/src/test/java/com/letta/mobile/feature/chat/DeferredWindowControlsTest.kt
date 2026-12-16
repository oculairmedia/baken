package com.letta.mobile.feature.chat

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import com.letta.mobile.feature.chat.screen.formatStoredSize
import androidx.compose.ui.test.assertIsDisplayed
import com.letta.mobile.feature.chat.screen.DeferredWindowControls
import com.letta.mobile.data.timeline.TimelineSemanticWindowResult
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DeferredWindowControlsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun explicitReadReplacesWindowAndPreviousRestoresOffset() {
        val offsets = mutableListOf<Long>()
        compose.setContent {
            DeferredWindowControls("row", encodedBytes = 23118L) { offset ->
                offsets += offset
                TimelineSemanticWindowResult.Text("window-$offset", if (offset == 0L) 10L else null, 20, 8, 1)
            }
        }
        compose.runOnIdle { org.junit.Assert.assertTrue(offsets.isEmpty()) }
        compose.onNodeWithContentDescription("Expand stored content").performClick()
        compose.onNodeWithText("window-0").assertIsDisplayed()
        // The page number is derived from history depth, so it always describes the offset shown.
        compose.onNodeWithText("Page 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("Next page").performClick()
        compose.onNodeWithText("window-10").assertIsDisplayed()
        compose.onNodeWithText("Page 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous page").performClick()
        compose.onNodeWithText("window-0").assertIsDisplayed()
        compose.onNodeWithText("Page 1").assertIsDisplayed()
        compose.runOnIdle { org.junit.Assert.assertEquals(listOf(0L, 10L, 0L), offsets) }
    }

    @Test fun theLastPageOffersNoNextAndTheFirstOffersNoPrevious() {
        compose.setContent {
            DeferredWindowControls("row", encodedBytes = null) { offset ->
                TimelineSemanticWindowResult.Text("window-$offset", null, 20, 8, 1)
            }
        }
        compose.onNodeWithContentDescription("Expand stored content").performClick()
        compose.onNodeWithText("window-0").assertIsDisplayed()
        // A single-page body still reads as a page, but neither direction is offered.
        compose.onNodeWithContentDescription("Next page").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous page").assertIsNotEnabled()
    }

    @Test fun theCardStaysClosedUntilItIsOpenedAndReadsOnceWhenItIs() {
        var reads = 0
        compose.setContent {
            DeferredWindowControls("row", encodedBytes = 23118L) { offset ->
                reads++
                TimelineSemanticWindowResult.Text("window-$offset", null, 20, 8, 1)
            }
        }
        // Closed: the header names the row and its size, and nothing has been read. A stored body
        // can be megabytes, so opening the conversation must not decode one.
        compose.onNodeWithText("Stored content").assertIsDisplayed()
        compose.onNodeWithText("22.6 KB").assertIsDisplayed()
        compose.runOnIdle { org.junit.Assert.assertEquals(0, reads) }

        // Opening IS the read: there is no second "View content" step, because nothing else can
        // be done with a closed card.
        compose.onNodeWithContentDescription("Expand stored content").performClick()
        compose.onNodeWithText("window-0").assertIsDisplayed()
        compose.runOnIdle { org.junit.Assert.assertEquals(1, reads) }

        // Collapsing hides the body without re-reading it when reopened.
        compose.onNodeWithContentDescription("Collapse stored content").performClick()
        compose.onNodeWithText("window-0").assertDoesNotExist()
        compose.onNodeWithContentDescription("Expand stored content").performClick()
        compose.runOnIdle { org.junit.Assert.assertEquals(1, reads) }
    }

    @Test fun sizesReadInTheUnitAGlanceCanJudge() {
        org.junit.Assert.assertEquals("512 B", formatStoredSize(512))
        org.junit.Assert.assertEquals("22.6 KB", formatStoredSize(23118))
        org.junit.Assert.assertEquals("1.5 MB", formatStoredSize(1_572_864))
    }

    @Test fun aHorizontalSwipeTurnsThePage() {
        compose.setContent {
            DeferredWindowControls("row", encodedBytes = 4096L) { offset ->
                TimelineSemanticWindowResult.Text("window-$offset", if (offset == 0L) 10L else null, 20, 8, 1)
            }
        }
        compose.onNodeWithContentDescription("Expand stored content").performClick()
        compose.onNodeWithText("window-0").assertIsDisplayed()

        // Swiping left turns forward, the way a page does. The arrows do the same thing for
        // anyone who would rather tap.
        compose.onNodeWithText("window-0").performTouchInput { swipeLeft() }
        compose.onNodeWithText("window-10").assertIsDisplayed()
        compose.onNodeWithText("Page 2").assertIsDisplayed()

        compose.onNodeWithText("window-10").performTouchInput { swipeRight() }
        compose.onNodeWithText("window-0").assertIsDisplayed()
        compose.onNodeWithText("Page 1").assertIsDisplayed()
    }
}
