@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.timeline.rows

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.ui.chat.surface.ChatImageActions
import ca.oculair.baken.ui.chat.surface.LocalChatImageActions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost

/** letta-mobile-bglj6.1.23: the phone's image viewer gestures and actions (the legacy ChatImageViewer). */
class TouchImageViewerTest {
    private val container = Size(1000f, 2000f)
    private val images = listOf(
        UiMediaAttachment(base64 = "", mediaType = "image/png"),
        UiMediaAttachment(base64 = "", mediaType = "image/jpeg"),
    )

    @Test
    fun doubleTapZoomsToTwoAndAHalfAndBack() {
        val zoomed = doubleTapImageTransform(ImageTransformState(), Offset(500f, 1000f), container)
        assertEquals(DoubleTapImageScale, zoomed.scale)
        assertEquals(ImageTransformState(), doubleTapImageTransform(zoomed, Offset(500f, 1000f), container))
    }

    @Test
    fun pinchIsClampedToFiveTimesAndPanStaysInsideTheImage() {
        val pinched = applyImageTransformGesture(ImageTransformState(), ImageGestureFrame(10f, Offset.Zero, Offset(500f, 1000f)), container)
        assertEquals(MaxImageScale, pinched.scale)
        val panned = applyImageTransformGesture(pinched, ImageGestureFrame(1f, Offset(1e6f, -1e6f), Offset(500f, 1000f)), container)
        // At 5x the image overhangs by 2x its size on each side.
        assertEquals(Offset(2000f, -4000f), panned.offset)
        // Pinching back under 1x snaps to rest.
        assertEquals(ImageTransformState(),
        applyImageTransformGesture(pinched, ImageGestureFrame(0.1f, Offset.Zero, Offset.Zero), container))
    }

    @Test
    fun onlyAVerticalSwipeAtRestDismisses() {
        assertTrue(shouldDismissImageViewer(scale = 1f, verticalDragDistance = 200f))
        assertTrue(shouldDismissImageViewer(scale = 1f, verticalDragDistance = -200f))
        assertFalse(shouldDismissImageViewer(scale = 1f, verticalDragDistance = 100f))
        assertFalse(shouldDismissImageViewer(scale = 2f, verticalDragDistance = 400f))
    }

    private val preview = images.first().copy(
        original = ca.oculair.baken.data.media.OriginalImage("m1", 0, 3),
        base64 = java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(24, 24, 1), "png", it)
        }.let { java.util.Base64.getEncoder().encodeToString(it.toByteArray()) },
    )

    private fun sample(width: Int): UiMediaAttachment {
        val bitmap = java.awt.image.BufferedImage(width, width / 2, 1)
        val g = bitmap.createGraphics()
        g.color = java.awt.Color(35, 115, 150)
        g.fillRect(0, 0, width, width)
        g.color = java.awt.Color.ORANGE
        g.fillOval(width / 3, width / 12, width / 3, width / 3)
        g.dispose()
        val bytes = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(bitmap, "png", bytes)
        return preview.copy(base64 = java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()))
    }

    @Test
    fun viewerPictures() {
        val folder = java.io.File("/tmp/viewer-look").apply { mkdirs() }
        for (width in listOf(360, 1200)) for (theme in listOf("light", "dark")) {
            for (state in listOf("preview", "original", "failed")) {
                runDesktopComposeUiTest(width = width, height = 680) {
                    val small = sample(96)
                    val colors = if (theme == "dark") androidx.compose.material3.darkColorScheme()
                    else androidx.compose.material3.lightColorScheme()
                    setContent {
                        MaterialTheme(colorScheme = colors) {
                            CompositionLocalProvider(
                                LocalLettaHost provides LettaHost(input = LettaInput.Touch),
                                LocalOriginalImage provides {
                                    when (state) {
                                        "preview" -> kotlinx.coroutines.awaitCancellation()
                                        "original" -> sample(1200).copy(original = null)
                                        else -> null
                                    }
                                },
                                LocalChatImageActions provides ChatImageActions(save = {}, share = {}),
                            ) { ChatImageViewerContent(listOf(small), 0) {} }
                        }
                    }
                    waitForIdle()
                    val shot = onAllNodes(isRoot())[1].captureToImage()
                    javax.imageio.ImageIO.write(shot.toAwtImage(), "png", folder.resolve("$width-$theme-$state.png"))
                }
            }
        }
    }

    @Test
    fun offlineKeepsPreview() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalOriginalImage provides { error("offline") }) {
                ChatImageViewerContent(listOf(preview), 0) {}
            }
        }
        onNodeWithText("Showing preview because the original is unavailable.").assertIsDisplayed()
        onNodeWithContentDescription("Attachment fullscreen").assertIsDisplayed()
    }

    @Test
    fun legacyImageNeedsNoFetch() = runComposeUiTest {
        var fetched = false
        setContent {
            CompositionLocalProvider(LocalOriginalImage provides { fetched = true; null }) {
                ChatImageViewerContent(listOf(preview.copy(original = null)), 0) {}
            }
        }
        onNodeWithContentDescription("Attachment fullscreen").assertIsDisplayed()
        runOnIdle { assertFalse(fetched) }
    }

    @Test
    fun swipeCancelsOriginal() = runComposeUiTest {
        var cancelled = false
        setContent {
            CompositionLocalProvider(LocalOriginalImage provides {
                try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
            }) {
                ChatImageViewerContent(listOf(preview, images.last()), 0) {}
            }
        }
        onNodeWithContentDescription("Attachment fullscreen").performTouchInput { swipeLeft() }
        runOnIdle { assertTrue(cancelled) }
    }

    @Test
    fun closeReleasesOriginal() = runComposeUiTest {
        val open = androidx.compose.runtime.mutableStateOf(true)
        lateinit var ref: java.lang.ref.WeakReference<UiMediaAttachment>
        setContent {
            if (open.value) CompositionLocalProvider(LocalOriginalImage provides {
                preview.copy(original = null).also { ref = java.lang.ref.WeakReference(it) }
            }) { ChatImageViewerContent(listOf(preview), 0) {} }
        }
        runOnIdle { assertTrue(ref.get() != null); open.value = false }
        waitForIdle()
        waitUntil(timeoutMillis = 5000) { System.gc(); ref.get() == null }
    }

    @Test
    fun previewActionsReceiveOnlyTheOriginal() = runComposeUiTest {
        val ref = ca.oculair.baken.data.media.OriginalImage("m1", 2, 3)
        val original = images.first().copy(base64 = "YWJj")
        val saved = mutableListOf<UiMediaAttachment>()
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalLettaHost provides LettaHost(input = LettaInput.Touch),
                    LocalOriginalImage provides { if (it == ref) original else null },
                    LocalChatImageActions provides ChatImageActions(save = { saved += it }, share = { saved += it }),
                ) {
                    ChatImageViewerContent(listOf(images.last().copy(original = ref)), 0) {}
                }
            }
        }
        onNodeWithContentDescription("Save image").performClick()
        onNodeWithContentDescription("Share image").performClick()
        runOnIdle { assertEquals(listOf(original, original), saved) }
    }

    @Test
    fun theTopBarSharesAndSavesTheImageOnScreen() = runComposeUiTest {
        val shared = mutableListOf<UiMediaAttachment>()
        val saved = mutableListOf<UiMediaAttachment>()
        var dismissed = false
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalLettaHost provides LettaHost(input = LettaInput.Touch),
                    LocalChatImageActions provides ChatImageActions(save = { saved += it }, share = { shared += it }),
                ) {
                    ChatImageViewerContent(images = images, initialIndex = 1, onDismiss = { dismissed = true })
                }
            }
        }
        onNodeWithContentDescription("Share image").performClick()
        onNodeWithContentDescription("Save image").performClick()
        runOnIdle {
            assertEquals(listOf(images[1]), shared)
            assertEquals(listOf(images[1]), saved)
        }
        onNodeWithContentDescription("Close image viewer").performClick()
        runOnIdle { assertTrue(dismissed) }
    }

    @Test
    fun doubleTappingAPageZoomsIt() = runComposeUiTest {
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLettaHost provides LettaHost(input = LettaInput.Touch)) {
                    ChatImageViewerContent(images = images.take(1), initialIndex = 0, onDismiss = {})
                }
            }
        }
        val page = onNode(SemanticsMatcher.keyIsDefined(ChatImageViewerScaleKey))
        page.performTouchInput { doubleClick() }
        waitForIdle()
        onNode(SemanticsMatcher.expectValue(ChatImageViewerScaleKey, DoubleTapImageScale)).assertExists()
    }
}
