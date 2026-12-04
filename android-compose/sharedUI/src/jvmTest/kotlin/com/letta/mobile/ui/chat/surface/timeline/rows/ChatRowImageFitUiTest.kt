@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline.rows

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.media.UiMediaAttachment
import com.letta.mobile.data.model.UiToolCall
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.surface.RecordingChatActions
import com.letta.mobile.ui.common.GroupPosition
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.LocalLettaHost
import com.letta.mobile.ui.theme.ChatRowDimens
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.LocalReducedMotion
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Large decoded attachments must retain all their content in every real timeline row. */
class ChatRowImageFitUiTest {
    private data class Environment(val width: Int, val host: LettaHost)

    private enum class RowKind { Message, ToolMessage, Prompt, InlineReadTool, FoldedReadRun, OpenedReadRun }

    private val phone = Environment(360, LettaHost.Touch)
    private val desktop = Environment(900, LettaHost.Pointer)
    private val square = imageAttachment(1024, 1024)
    private val tall = imageAttachment(1024, 2048)

    @Test
    fun phoneSquareFillsItsColumnAndOpensTheViewer() = checkSquare(phone)

    @Test
    fun desktopSquareFillsItsColumnAndOpensTheViewer() = checkSquare(desktop)

    @Test
    fun phoneTallImageFitsWholeInsideTheCap() = checkTall(phone)

    @Test
    fun desktopTallImageFitsWholeInsideTheCap() = checkTall(desktop)

    @Test
    fun phoneCarouselFitsWholeImagesInUniformCells() = checkGrid(phone)

    @Test
    fun desktopCarouselFitsWholeImagesInUniformCells() = checkGrid(desktop)

    @Test
    fun aVeryWideImageKeepsAVisibleTappableStrip() {
        runDesktopComposeUiTest(width = 1100, height = 1600) {
            show(phone, RowKind.Message, listOf(imageAttachment(4000, 2)))
            awaitImages(1)
            val minPx = with(density) { LettaDimens.Control.minTouchTarget.toPx() }
            assertTrue(imageBounds().height >= minPx - 1f, "a 2000:1 image must not collapse to 0 px")
        }
    }

    @Test
    fun storedPointersKeepThePlaceholderHeight() = checkPlaceholder(UiMediaAttachment("", "image/png", storedByteSize = 100))

    @Test
    fun failedDecodesKeepThePlaceholderHeight() = checkPlaceholder(UiMediaAttachment("invalid", "image/png"))

    @Test
    fun resolutionAndEncodingDoNotChangeGeometryOnTheSameSurface() {
        val smaller = imageAttachment(512, 512, "jpeg")
        for (environment in listOf(phone, desktop)) {
            val bounds = mutableListOf<Rect>()
            for (attachment in listOf(square, smaller)) {
                runDesktopComposeUiTest(width = 1100, height = 1600) {
                    show(environment, RowKind.Message, listOf(attachment))
                    awaitImages(1)
                    bounds += imageBounds()
                }
            }
            assertEquals(bounds[0], bounds[1], "1024 PNG and 512 JPEG share their row geometry")
        }
    }

    @Test
    fun corruptImageHasAnExplicitFailureReasonInTheTimeline() = runDesktopComposeUiTest(width = 1100, height = 1600) {
        show(desktop, RowKind.FoldedReadRun, listOf(UiMediaAttachment("invalid", "image/png")))
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Image unavailable: invalid image data").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Image unavailable: invalid image data").assertExists()
    }

    @Test
    fun missingImageHasAnExplicitFailureReasonInTheTimeline() = runDesktopComposeUiTest(width = 1100, height = 1600) {
        show(desktop, RowKind.FoldedReadRun, listOf(UiMediaAttachment("", "image/png")))
        onNodeWithText("Image unavailable: image data is missing").assertExists()
    }

    private fun checkSquare(environment: Environment) {
        for (kind in RowKind.entries) {
            runDesktopComposeUiTest(width = 1100, height = 1600) {
                val tappedIndex = show(environment, kind, listOf(square))
                awaitImages(1)
                val bounds = imageBounds()
                assertNear(bounds.width, bounds.height, "$kind square aspect")
                // A 1024 px source is larger than the box, so it fits to the box's height cap.
                val cap = with(density) { SINGLE_MAX_DP.dp.toPx() }
                assertTrue(bounds.height <= cap + 1f, "$kind square stays inside the cap: ${bounds.height} > $cap")
                if (kind == RowKind.Message) assertNear(cap, bounds.height, "$kind fills the cap")
                assertPaintedAspect(0, 1f)
                onNode(
                    hasClickAction() and hasAnyAncestor(hasTestTag(ChatRowTestTags.IMAGE_GRID)), useUnmergedTree = true,
                ).performClick()
                assertEquals(0, tappedIndex.value, "viewer opens the tapped square")
                onNodeWithContentDescription("Close image viewer").assertExists().performClick()
                onNodeWithContentDescription("Close image viewer").assertDoesNotExist()
            }
        }
    }

    private fun checkTall(environment: Environment) {
        for (kind in RowKind.entries) {
            runDesktopComposeUiTest(width = 1100, height = 1600) {
                show(environment, kind, listOf(tall))
                awaitImages(1)
                val bounds = imageBounds()
                assertNear(with(density) { SINGLE_MAX_DP.dp.toPx() }, bounds.height, "$kind portrait cap")
                assertNear(bounds.height / 2, bounds.width, "$kind keeps the 1:2 aspect")
                assertPaintedAspect(0, 0.5f)
            }
        }
    }

    private fun checkGrid(environment: Environment) {
        for (kind in RowKind.entries) {
            runDesktopComposeUiTest(width = 1100, height = 1600) {
                val tappedIndex = show(environment, kind, listOf(square, tall))
                awaitImages(2)
                val images = onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true).fetchSemanticsNodes()
                // Every cell of the carousel has the one fixed size, whatever the image's own aspect (a cell
                // the viewport clips is narrower, never wider).
                images.forEach {
                    assertNear(with(density) { CAROUSEL_ITEM_HEIGHT_DP.dp.toPx() }, it.boundsInRoot.height, "$kind uniform height")
                    assertTrue(it.boundsInRoot.width <= with(density) { CAROUSEL_ITEM_WIDTH_DP.dp.toPx() } + 1f, "$kind cell width")
                }
                assertNear(with(density) { CAROUSEL_ITEM_WIDTH_DP.dp.toPx() }, images.first().boundsInRoot.width, "$kind first cell width")
                assertPaintedAspect(0, 1f)
                // A cell the narrow phone viewport clips is only partly on screen: its pixels are checked once whole.
                if (images[1].boundsInRoot.width >= with(density) { CAROUSEL_ITEM_WIDTH_DP.dp.toPx() } - 1f) assertPaintedAspect(1, 0.5f)
                assertImageTaps(tappedIndex, kind)
            }
        }
    }

    private fun checkPlaceholder(attachment: UiMediaAttachment) {
        for (environment in listOf(phone, desktop)) {
            runDesktopComposeUiTest(width = 1100, height = 1600) {
                show(environment, RowKind.Message, listOf(attachment))
                val grid = onNodeWithTag(ChatRowTestTags.IMAGE_ITEM + 0, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertNear(with(density) { ChatRowDimens.imageSingleHeight.toPx() }, grid.height, "placeholder height")
                val widthCap = if (environment.host == LettaHost.Touch) environment.width else SINGLE_MAX_WIDTH_DP
                assertNear(with(density) { widthCap.dp.toPx() }, grid.width, "placeholder width")
                if (attachment.storedByteSize != null) onNodeWithText("Image not loaded").assertExists()
            }
        }
    }

    private fun ComposeUiTest.assertImageTaps(tappedIndex: MutableState<Int?>, kind: RowKind) {
        for (index in 0 until 2) {
            tappedIndex.value = null
            onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true)[index]
                .performTouchInput { click() }
            assertEquals(index, tappedIndex.value, "$kind viewer opens tapped image $index")
            onNodeWithContentDescription("Close image viewer").assertExists().performClick()
            onNodeWithContentDescription("Close image viewer").assertDoesNotExist()
        }
    }

    private fun ComposeUiTest.show(
        environment: Environment, kind: RowKind, attachments: List<UiMediaAttachment>,
    ): MutableState<Int?> {
        val tappedIndex = mutableStateOf<Int?>(null)
        var viewer by mutableStateOf<Pair<List<UiMediaAttachment>, Int>?>(null)
        val callbacks = ChatRowCallbacks(
            actions = RecordingChatActions(), host = ChatSurfaceHost(),
            onImageTap = { images, index ->
                tappedIndex.value = index
                viewer = images to index
            },
        )
        setContent {
            CompositionLocalProvider(LocalLettaHost provides environment.host, LocalReducedMotion provides true) {
                MaterialTheme(colorScheme = lightColorScheme(surfaceVariant = Color.White)) {
                    Box(Modifier.width(environment.width.dp)) {
                        val opened = if (kind == RowKind.OpenedReadRun) setOf(RUN_ID) else emptySet()
                        RenderRow(row(kind, attachments), rowContext(itemState = renderState(collapsedRunIds = opened)), callbacks)
                    }
                    viewer?.let { (images, index) ->
                        assertEquals(attachments, images, "viewer receives this row's images")
                        ChatImageViewer(images, index) { viewer = null }
                    }
                }
            }
        }
        return tappedIndex
    }

    private fun row(kind: RowKind, attachments: List<UiMediaAttachment>): ChatRenderItem {
        val role = when (kind) {
            RowKind.Prompt -> "user"
            RowKind.ToolMessage -> "tool"
            else -> "assistant"
        }
        val message = message("image-message", role, "").copy(attachments = attachments)
        if (kind !in setOf(RowKind.InlineReadTool, RowKind.FoldedReadRun, RowKind.OpenedReadRun)) return single(message)
        val read = message.copy(
            runId = RUN_ID, attachments = emptyList(),
            toolCalls = listOf(UiToolCall(
                name = "Read", arguments = """{"file_path":"/tmp/large.png"}""", result = "[Image: large.png]",
                status = "success", toolCallId = "read-image", generatedImageAttachments = attachments,
            )),
        )
        if (kind == RowKind.InlineReadTool) return single(read.copy(runId = null))
        return ChatRenderItem.RunBlock(RUN_ID, listOf(read to GroupPosition.None))
    }

    private fun ComposeUiTest.awaitImages(count: Int) {
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true).fetchSemanticsNodes().size == count
        }
    }

    private fun ComposeUiTest.imageBounds(): Rect =
        onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true).fetchSemanticsNodes().single().boundsInRoot

    /** Pixel bounds and both end bands distinguish Fit from a cropped image in an otherwise correct cell. */
    private fun ComposeUiTest.assertPaintedAspect(index: Int, aspect: Float): Rect {
        val image = onAllNodesWithContentDescription(IMAGE_DESCRIPTION, useUnmergedTree = true)[index]
            .captureToImage().toAwtImage()
        val painted = paintedBounds(image)
        assertTrue(abs(painted.width / painted.height / aspect - 1) <= 0.01f, "painted aspect: $painted, expected $aspect")
        val x = painted.center.x.toInt()
        assertEquals(TOP_COLOR, image.getRGB(x, (painted.top + painted.height / 10).toInt()), "source top remains visible")
        assertEquals(BOTTOM_COLOR, image.getRGB(x, (painted.bottom - painted.height / 10).toInt()), "source bottom remains visible")
        return painted
    }

    private fun paintedBounds(image: BufferedImage): Rect {
        // Recover subpixel edges from coverage against the known white surface. Integer bounds
        // alone can be off by >1% for a 15px-wide marker in the pointer prompt's compact strip.
        val (left, right) = paintedSpan(image.width) { image.getRGB(it, image.height / 2) }
        val (top, bottom) = paintedSpan(image.height) { image.getRGB(image.width / 2, it) }
        return Rect(left, top, right, bottom)
    }

    private fun paintedSpan(length: Int, pixel: (Int) -> Int): Pair<Float, Float> {
        val first = (0 until length).firstOrNull { coverage(pixel(it)) > 0.1f }
        val last = (0 until length).lastOrNull { coverage(pixel(it)) > 0.1f }
        assertNotNull(first, "decoded pixels must be painted")
        assertNotNull(last, "decoded pixels must be painted")
        return first + 1 - coverage(pixel(first)) to last + coverage(pixel(last))
    }

    private fun coverage(argb: Int): Float {
        val red = argb shr 16 and 0xFF
        val green = argb shr 8 and 0xFF
        val blue = argb and 0xFF
        return (maxOf(red, green, blue) - minOf(red, green, blue)) / 255f
    }

    private fun assertNear(expected: Float, actual: Float, reason: String) {
        assertTrue(abs(expected - actual) <= 1f, "$reason: expected $expected px, actual $actual px")
    }

    private fun imageAttachment(width: Int, height: Int, format: String = "png"): UiMediaAttachment {
        val type = if (format == "png") BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val image = BufferedImage(width, height, type)
        // Inset colour markers avoid the surface's rounded corners and 1dp pointer border.
        // Their rectangle has exactly the source aspect and a known fraction of its height.
        val insetX = width * MARKER_INSET / SOURCE_WIDTH
        val insetY = height * MARKER_INSET / SOURCE_WIDTH
        for (y in insetY until height - insetY) {
            val color = when {
                y < height / 4 -> TOP_COLOR
                y >= height * 3 / 4 -> BOTTOM_COLOR
                else -> BODY_COLOR
            }
            for (x in insetX until width - insetX) image.setRGB(x, y, color)
        }
        val bytes = ByteArrayOutputStream().use { output ->
            assertTrue(ImageIO.write(image, format, output))
            output.toByteArray()
        }
        val attachment = UiMediaAttachment(Base64.encode(bytes), "image/$format")
        val decoded = assertNotNull(com.letta.mobile.ui.chat.surface.ChatImageBitmaps.decode(attachment.base64))
        assertEquals(width, decoded.width)
        assertEquals(height, decoded.height)
        return attachment
    }

    private companion object {
        const val IMAGE_DESCRIPTION = "Attached image"
        const val RUN_ID = "large-image-run"
        // Independent acceptance value: reverting the production cap must not change the oracle.
        const val SINGLE_MAX_DP = 280
        const val SINGLE_MAX_WIDTH_DP = 360
        const val CAROUSEL_ITEM_WIDTH_DP = 220
        const val CAROUSEL_ITEM_HEIGHT_DP = 160
        const val SOURCE_WIDTH = 1024
        const val MARKER_INSET = 128
        const val PAINTED_FRACTION = 0.75f
        const val TOP_COLOR = -65536
        const val BODY_COLOR = -16776961
        const val BOTTOM_COLOR = -16711936
    }
}
