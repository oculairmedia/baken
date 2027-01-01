@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.markdown

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import kotlinx.coroutines.CompletableDeferred
import ca.oculair.baken.ui.chat.surface.timeline.rows.ChatReplyViewer
import coil3.PlatformContext
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Size
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals

/** Exercise the actual loading slot and semantics without a network or an Android device. */
class ReplyImageUiTest {
    @Test
    fun cappedWithoutUpscaling() {
        val request = replyImageRequest(PlatformContext.INSTANCE, "https://example.org/icon")
        assertEquals(Precision.INEXACT, request.precision)
        assertEquals(Size(2048, 2048), request.maxBitmapSize)
    }

    @Test
    fun blankAltHasLabelAndNaturalSize() = runComposeUiTest {
        val painter = object : androidx.compose.ui.graphics.painter.Painter() {
            override val intrinsicSize = androidx.compose.ui.geometry.Size(42f, 21f)
            override fun androidx.compose.ui.graphics.drawscope.DrawScope.onDraw() = Unit
        }
        setContent {
            ReplyImage(ReplyPart.Picture("", "https://example.org/image"), ReplyImageLoader { painter })
        }
        val bounds = onNodeWithContentDescription("Image").getUnclippedBoundsInRoot()
        assertEquals(42.dp, bounds.width)
        assertEquals(21.dp, bounds.height)
    }

    @Test
    fun retryExpandsOnlyOnSuccessAndAnnouncesAlt() = runComposeUiTest {
        val result = CompletableDeferred<Unit>()
        var requests = 0
        val loader = ReplyImageLoader {
            requests++
            result.await()
            if (requests == 1) null else ColorPainter(Color.Blue)
        }
        setContent {
            MaterialTheme {
                Box(Modifier.testTag("slot")) {
                    ReplyImage(ReplyPart.Picture("neutral", "https://example.org/image"), loader)
                }
            }
        }
        val slot = onNodeWithTag("slot")
        assertTrue(slot.getUnclippedBoundsInRoot().height <= 80.dp)
        result.complete(Unit)
        waitForIdle()
        assertTrue(slot.getUnclippedBoundsInRoot().height <= 80.dp)
        assertEquals(1, requests)
        onNodeWithText("Retry").performClick()
        onNodeWithContentDescription("neutral").assertExists()
        assertEquals(2, requests)
        assertEquals(160.dp, slot.getUnclippedBoundsInRoot().height)
    }

    @Test
    fun growingReplyRetainsBodyAndSingleRequest() = runComposeUiTest {
        val source = mutableStateOf("earlier")
        var entries = 0
        var requests = 0
        val renderer = SharedRichMarkdownRenderer { body, _, _, _ ->
            remember { if (body.startsWith("earlier")) entries++ else 0 }
        }
        val loader = ReplyImageLoader { requests++; ColorPainter(Color.Blue) }
        setContent {
            CompositionLocalProvider(LocalReplyLoader provides loader, LocalSharedRichMarkdownRenderer provides renderer) {
                SharedMarkdownText(text = source.value, isStreaming = true)
            }
        }
        for (chunk in listOf("\n\n![", "alt](https://example.org/image", ")", "\n\nmore", " and more")) {
            runOnIdle { source.value += chunk }
            waitForIdle()
        }
        assertEquals(1, entries)
        assertEquals(1, requests)
    }

    @Test
    fun chatViewerReusesDecodedPreview() = runComposeUiTest {
        var requests = 0
        val loader = ReplyImageLoader { requests++; ColorPainter(Color.Blue) }
        setContent {
            CompositionLocalProvider(LocalReplyViewer provides ChatReplyViewer) {
                ReplyImage(ReplyPart.Picture("neutral", "https://example.org/image"), loader)
            }
        }
        onNodeWithContentDescription("neutral").performClick()
        onNodeWithTag("chat-image-viewer").assertExists()
        assertEquals(1, requests)
    }
}
