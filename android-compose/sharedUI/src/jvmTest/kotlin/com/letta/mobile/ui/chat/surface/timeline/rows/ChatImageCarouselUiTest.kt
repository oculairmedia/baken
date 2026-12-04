@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline.rows

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.media.UiMediaAttachment
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.surface.RecordingChatActions
import com.letta.mobile.ui.common.GroupPosition
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.LocalLettaHost
import com.letta.mobile.ui.theme.LocalReducedMotion
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A message's images are bounded and reachable: one image fits a max box whatever its aspect, and
 * several share a carousel in which every image can be scrolled to and opens the viewer at its own
 * index. Written against the semantics tree only (content descriptions, bounds, scroll actions), so it
 * states the behaviour rather than one layout.
 */
class ChatImageCarouselUiTest {
    private val wideScreenshot = screenshot(1600, 1000, Color(0x2B6CB0), Color(0xEDF2F7))

    @Test
    fun aWideScreenshotOnDesktopFitsTheMaxBox() {
        for (role in listOf("assistant", "user")) {
            runDesktopComposeUiTest(width = 1100, height = 1000) {
                show(LettaHost.Pointer, role, listOf(wideScreenshot))
                awaitImages(1)
                val bounds = singleImageBounds()
                val maxWidth = with(density) { MAX_WIDTH_DP.dp.toPx() }
                val maxHeight = with(density) { MAX_HEIGHT_DP.dp.toPx() }
                assertTrue(bounds.width <= maxWidth + 1f, "$role: ${bounds.width}px wide, cap $maxWidth")
                assertTrue(bounds.height <= maxHeight + 1f, "$role: ${bounds.height}px tall, cap $maxHeight")
                assertEquals(1.6f, bounds.width / bounds.height, 0.02f, "$role keeps the 16:10 aspect")
            }
        }
    }

    @Test
    fun aWideScreenshotOnAPhoneKeepsTheBubbleWidthAndCapsTheHeight() = runDesktopComposeUiTest(width = 1100, height = 1000) {
        show(LettaHost.Touch, "assistant", listOf(wideScreenshot), width = 360)
        awaitImages(1)
        val bounds = singleImageBounds()
        assertTrue(bounds.height <= with(density) { MAX_HEIGHT_DP.dp.toPx() } + 1f, "phone height capped: ${bounds.height}")
        assertTrue(bounds.width <= with(density) { 360.dp.toPx() } + 1f, "phone width stays inside the column: ${bounds.width}")
        assertTrue(bounds.width > with(density) { 300.dp.toPx() }, "phone image still spans the column: ${bounds.width}")
    }

    @Test
    fun aSmallImageIsNeverUpscaled() = runDesktopComposeUiTest(width = 1100, height = 1000) {
        show(LettaHost.Pointer, "assistant", listOf(screenshot(120, 80, Color.RED, Color.WHITE)))
        awaitImages(1)
        val bounds = singleImageBounds()
        // 120 x 80 px at the test density (1 px per dp): its own size, not stretched to the box.
        assertTrue(bounds.width <= with(density) { 120.dp.toPx() } + 1f, "a small image keeps its size: ${bounds.width}")
    }

    @Test
    fun everyImageOfSixIsReachableInTheCarouselOnDesktop() = checkSixReachable(LettaHost.Pointer, "assistant")

    @Test
    fun everyImageOfSixIsReachableInThePromptCarouselOnAPhone() = checkSixReachable(LettaHost.Touch, "user")

    @Test
    fun aPointerCarouselHasArrowsAndAPositionIndicator() = runDesktopComposeUiTest(width = 1100, height = 1000) {
        show(LettaHost.Pointer, "assistant", palette(6))
        awaitImages(4)
        onNodeWithContentDescription("Next image", useUnmergedTree = true).assertExists()
        onNodeWithContentDescription("Previous image", useUnmergedTree = true).assertDoesNotExist()
        onNode(androidx.compose.ui.test.hasText("1 / 6"), useUnmergedTree = true).assertExists()
        onNodeWithContentDescription("Next image", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithContentDescription("Previous image", useUnmergedTree = true).assertExists()
    }

    @Test
    fun aPhoneCarouselSwipesWithoutArrows() = runDesktopComposeUiTest(width = 1100, height = 1000) {
        show(LettaHost.Touch, "assistant", palette(6), width = 360)
        awaitImages(1)
        onNodeWithContentDescription("Next image", useUnmergedTree = true).assertDoesNotExist()
    }

    /** Scrolls the carousel to each index in turn and taps every fully shown image: all six open at their own index. */
    private fun checkSixReachable(host: LettaHost, role: String) = runDesktopComposeUiTest(width = 1100, height = 1000) {
        val images = palette(6)
        val tapped = show(host, role, images, width = if (host == LettaHost.Touch) 360 else 900)
        awaitImages(1)
        val reached = mutableSetOf<Int>()
        for (scrollTo in 0 until images.size) {
            val scrollers = onAllNodes(
                hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(ChatRowTestTags.IMAGE_GRID)), useUnmergedTree = true,
            )
            if (scrollers.fetchSemanticsNodes().isNotEmpty()) scrollers[0].performScrollToIndex(scrollTo)
            waitForIdle()
            val shown = onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true)
            // Closing the viewer may relayout the strip, so each image is looked up afresh by position.
            for (position in 0 until shown.fetchSemanticsNodes().size) {
                reached += tapIfWhole(shown, position, tapped)
            }
        }
        assertEquals((0 until images.size).toSet(), reached, "every image is reachable and opens at its own index")
    }

    /** Taps the image at [position] when it is wholly on screen; returns the palette index it opened (none when clipped). */
    private fun ComposeUiTest.tapIfWhole(
        shown: SemanticsNodeInteractionCollection, position: Int, tapped: androidx.compose.runtime.MutableState<Int?>,
    ): Set<Int> {
        if (position >= shown.fetchSemanticsNodes().size) return emptySet()
        val node = shown[position]
        if (node.fetchSemanticsNode().boundsInRoot.width < with(density) { ITEM_WIDTH_DP.dp.toPx() } - 1f) return emptySet()
        val pixels = node.captureToImage().toAwtImage()
        val index = colorIndex(pixels.getRGB(pixels.width / 2, pixels.height / 2))
        tapped.value = null
        node.performTouchInput { click() }
        assertEquals(index, tapped.value, "tapping image $index opens the viewer at $index")
        onNodeWithTag(ChatRowTestTags.IMAGE_VIEWER).assertExists()
        onNodeWithContentDescription("Close image viewer").performClick()
        return setOf(index)
    }

    private fun ComposeUiTest.singleImageBounds() =
        onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true).fetchSemanticsNodes().single().boundsInRoot

    /** Writes before/after PNGs when `CHAT_IMAGES_SNAPSHOT_DIR` is set; otherwise only checks that the rows render. */
    @Test
    fun snapshots() {
        val directory = System.getenv("CHAT_IMAGES_SNAPSHOT_DIR")?.let(::File)
        val label = System.getenv("CHAT_IMAGES_SNAPSHOT_LABEL") ?: "after"
        directory?.mkdirs()
        val cases = mapOf("single-wide-screenshot" to listOf(wideScreenshot), "five-images" to palette(5))
        for ((name, attachments) in cases) {
            runDesktopComposeUiTest(width = 1100, height = 720) {
                show(LettaHost.Pointer, "user", attachments, width = 1100, framed = true)
                awaitImages(1)
                waitForIdle()
                val image = onRoot().captureToImage().toAwtImage()
                assertTrue(image.width > 0)
                if (directory != null) ImageIO.write(image, "png", File(directory, "$label-$name.png"))
            }
        }
    }

    private fun ComposeUiTest.show(
        host: LettaHost,
        role: String,
        attachments: List<UiMediaAttachment>,
        width: Int = 900,
        framed: Boolean = false,
    ): androidx.compose.runtime.MutableState<Int?> {
        val tappedIndex = mutableStateOf<Int?>(null)
        var viewer by mutableStateOf<Pair<List<UiMediaAttachment>, Int>?>(null)
        val callbacks = ChatRowCallbacks(
            actions = RecordingChatActions(), host = ChatSurfaceHost(),
            onImageTap = { images, index ->
                tappedIndex.value = index
                viewer = images to index
            },
        )
        val text = if (framed) "Here is the screen I mean, it looks wrong to me" else ""
        setContent {
            CompositionLocalProvider(LocalLettaHost provides host, LocalReducedMotion provides true) {
                MaterialTheme {
                    Box(Modifier.background(MaterialTheme.colorScheme.background).padding(if (framed) 24.dp else 0.dp)) {
                        Box(Modifier.width(if (framed) (width - 48).dp else width.dp)) {
                            val message = message("image-message", role, text).copy(attachments = attachments)
                            RenderRow(ChatRenderItem.Single(message, GroupPosition.None), rowContext(), callbacks)
                        }
                    }
                    viewer?.let { (images, index) -> ChatImageViewer(images, index) { viewer = null } }
                }
            }
        }
        return tappedIndex
    }

    private fun ComposeUiTest.awaitImages(atLeast: Int) {
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true).fetchSemanticsNodes().size >= atLeast
        }
    }

    /** [count] solid-colour images, each of a different aspect, whose colour says which one it is. */
    private fun palette(count: Int): List<UiMediaAttachment> = List(count) { index ->
        val color = Color(COLORS[index])
        screenshot(if (index % 2 == 0) 800 else 600, if (index % 3 == 0) 600 else 450, color, color)
    }

    /** The palette entry nearest to [argb]: which image a painted pixel belongs to. */
    private fun colorIndex(argb: Int): Int = COLORS.indices.minBy { index ->
        val c = COLORS[index]
        listOf(16, 8, 0).sumOf { shift -> ((c shr shift and 0xFF) - (argb shr shift and 0xFF)).let { it * it } }
    }

    /** A PNG that reads as a screenshot: a [top]-to-[bottom] wash with a few bars of "text". */
    private fun screenshot(width: Int, height: Int, top: Color, bottom: Color): UiMediaAttachment {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.paint = GradientPaint(0f, 0f, top, 0f, height.toFloat(), bottom)
        graphics.fillRect(0, 0, width, height)
        if (top != bottom) {
            graphics.color = Color(0xFF, 0xFF, 0xFF, 0xB0)
            for (row in 1..8) graphics.fillRoundRect(width / 14, row * height / 10, width * (4 + row % 3) / 10, height / 30, 8, 8)
        }
        graphics.dispose()
        val bytes = ByteArrayOutputStream().use { out -> ImageIO.write(image, "png", out); out.toByteArray() }
        return UiMediaAttachment(Base64.encode(bytes), "image/png")
    }

    private companion object {
        const val IMAGE_DESCRIPTION = "Attached image"
        const val MAX_WIDTH_DP = 360
        const val MAX_HEIGHT_DP = 280
        const val ITEM_WIDTH_DP = 220
        val COLORS = intArrayOf(0xE53935, 0x43A047, 0x1E88E5, 0xFDD835, 0x8E24AA, 0x00ACC1)
    }
}
