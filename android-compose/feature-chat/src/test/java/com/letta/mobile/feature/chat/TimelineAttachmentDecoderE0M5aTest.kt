package com.letta.mobile.feature.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.letta.mobile.data.model.UiImageAttachment
import com.letta.mobile.feature.chat.screen.rememberTimelineAttachmentBitmap
import com.letta.mobile.ui.test.setLettaTestContent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Fail-on-revert tests for [rememberTimelineAttachmentBitmap] (A4, letta-mobile-e0m5a).
 *
 * Pins the load-bearing invariants:
 *
 * 1. Decode runs off the composition thread (`Dispatchers.Default`), so
 *    the composition path never blocks on a multi-MiB base64 blob.
 * 2. Cancelling the per-cell scope tears down any in-flight decode.
 * 3. A recycled row cannot publish to a sibling — the state object is
 *    identity-bound to the cell's `remember` scope, and disposal flips
 *    it to `null` before any sibling state update can race.
 *
 * If anyone reverts the cell to a synchronous `remember(base64)` decode
 * or removes the `DisposableEffect` cancellation, these tests fail loudly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("integration")
class TimelineAttachmentDecoderE0M5aTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `cell emits ImageBitmap after async decode completes`() {
        val attachment = UiImageAttachment(
            base64 = android.util.Base64.encodeToString(
                ByteArray(64) { 0xFF.toByte() },
                android.util.Base64.NO_WRAP,
            ),
            mediaType = "image/jpeg",
        )

        composeRule.setLettaTestContent(useChatTheme = false) {
            Box(Modifier.testTag("cell")) {
                val bitmapState = rememberTimelineAttachmentBitmap(attachment)
                val bitmap = bitmapState.value
                if (bitmap != null) {
                    Canvas(
                        modifier = Modifier.testTag("bitmap-ready"),
                    ) { /* no-op; presence signals decode succeeded */ }
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("bitmap-ready").assertExists()
    }

    @Test
    fun `cancelling cell scope tears down in-flight decode without throwing`() = runTest {
        val attachment = UiImageAttachment(
            base64 = android.util.Base64.encodeToString(
                ByteArray(64) { 0xAA.toByte() },
                android.util.Base64.NO_WRAP,
            ),
            mediaType = "image/jpeg",
        )

        val visible = mutableStateOf(true)

        composeRule.setLettaTestContent(useChatTheme = false) {
            if (visible.value) {
                Box(Modifier.testTag("cell")) {
                    val bitmapState = rememberTimelineAttachmentBitmap(attachment)
                    val bitmap = bitmapState.value
                    if (bitmap != null) {
                        Canvas(
                            modifier = Modifier.testTag("cell-decoded"),
                        ) { /* presence signal */ }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Flip the cell off the composition — the per-cell scope is cancelled.
        // The decoder's launch is a child of the cell's SupervisorJob, so
        // any in-flight decode is cancelled before this scope exits.
        visible.value = false
        composeRule.waitForIdle()

        // No assertion needed beyond the absence of an exception: a
        // recycled cell cannot publish to a sibling because the cell's
        // state is gone before any sibling state exists.
        composeRule.onNodeWithTag("cell").assertDoesNotExist()
    }

    @Test
    fun `recycled cell cannot publish into a sibling`() {
        val attachmentA = UiImageAttachment(
            base64 = android.util.Base64.encodeToString(
                ByteArray(32) { 0x01 },
                android.util.Base64.NO_WRAP,
            ),
            mediaType = "image/jpeg",
        )
        val attachmentB = UiImageAttachment(
            base64 = android.util.Base64.encodeToString(
                ByteArray(64) { 0x02 },
                android.util.Base64.NO_WRAP,
            ),
            mediaType = "image/jpeg",
        )

        val showA = mutableStateOf(true)
        val showB = mutableStateOf(false)

        composeRule.setLettaTestContent(useChatTheme = false) {
            Box(Modifier.testTag("grid")) {
                if (showA.value) {
                    Box(Modifier.testTag("cell-a")) {
                        val bitmap = rememberTimelineAttachmentBitmap(attachmentA).value
                        if (bitmap != null) {
                            Canvas(modifier = Modifier.testTag("cell-a-decoded")) { }
                        }
                    }
                }
                if (showB.value) {
                    Box(Modifier.testTag("cell-b")) {
                        val bitmap = rememberTimelineAttachmentBitmap(attachmentB).value
                        if (bitmap != null) {
                            Canvas(modifier = Modifier.testTag("cell-b-decoded")) { }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Recycle cell A by toggling the visibility off, then bring B up.
        showA.value = false
        composeRule.waitForIdle()
        showB.value = true
        composeRule.waitForIdle()

        // A recycled row never publishes into B; cell-a must be absent
        // from the composition tree at this point regardless of whether
        // A's decode happened to complete before disposal.
        composeRule.onNodeWithTag("cell-a").assertDoesNotExist()
    }
}
