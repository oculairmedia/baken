package com.letta.mobile.feature.chat

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import com.letta.mobile.data.model.UiImageAttachment
import com.letta.mobile.feature.chat.screen.MessageAttachmentsGrid
import com.letta.mobile.feature.chat.screen.chatAttachmentImageCacheKey
import com.letta.mobile.feature.chat.screen.chatAttachmentImageDataUrl
import com.letta.mobile.ui.theme.LettaTheme
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@Tag("unit")
class MessageAttachmentsGridTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `thumbnail click reports tapped image index`() {
        var tappedIndex: Int? = null

        composeRule.setContent {
            LettaTheme {
                MessageAttachmentsGrid(
                    attachments = persistentListOf(
                        UiImageAttachment(base64 = OnePixelPngBase64, mediaType = "image/png"),
                        UiImageAttachment(base64 = OnePixelPngBase64, mediaType = "image/png"),
                    ),
                    onImageClick = { index -> tappedIndex = index },
                )
            }
        }

        composeRule.onAllNodesWithContentDescription("Chat image attachment")
            .assertCountEquals(2)
        composeRule.onAllNodesWithContentDescription("Chat image attachment")[1]
            .performClick()

        assertEquals(1, tappedIndex)
    }

    @Test
    fun `chat attachment image data url preserves raw base64 payload`() {
        val payload = "abc+/=="

        val dataUrl = chatAttachmentImageDataUrl(
            base64 = payload,
            mediaType = "image/jpeg",
        )

        assertEquals("data:image/jpeg;base64,abc+/==", dataUrl)
    }

    @Test
    fun `chat attachment cache key differentiates media type and payload`() {
        val pngKey = chatAttachmentImageCacheKey(
            base64 = "abc+/==",
            mediaType = "image/png",
        )
        val jpegKey = chatAttachmentImageCacheKey(
            base64 = "abc+/==",
            mediaType = "image/jpeg",
        )
        val otherPayloadKey = chatAttachmentImageCacheKey(
            base64 = "def+/==",
            mediaType = "image/png",
        )

        assertTrue(pngKey.startsWith("chat-attachment-image:image/png:"))
        assertNotEquals(pngKey, jpegKey)
        assertNotEquals(pngKey, otherPayloadKey)
    }

    private companion object {
        const val OnePixelPngBase64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAFgwJ/l2p9WQAAAABJRU5ErkJggg=="
    }
}
