@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.theme.lettaPageGutter
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Only the collapsed field shares horizontal space with the buttons. */
class TouchComposerBarAlignmentUiTest {
    @Test
    fun focusStacksTheFullWidthFieldAboveTheControlsWithoutMovingTheBar() = runDesktopComposeUiTest(
        width = WINDOW_WIDTH,
        height = WINDOW_HEIGHT,
    ) {
        show(ChatComposerUiState(canSend = true))
        checkEdgeToEdge()
        val input = onNodeWithTag(ComposerTestTags.INPUT)
        val plus = onNodeWithTag(ComposerTestTags.TOUCH_PLUS).fetchSemanticsNode().boundsInRoot
        assertTrue(input.fetchSemanticsNode().boundsInRoot.left >= plus.right)
        onNodeWithTag(ComposerTestTags.CONTROLS).assertDoesNotExist()
        snapshot("compact-collapsed.png")
        input.performClick()
        waitForIdle()
        checkStackedRows()
        checkEdgeToEdge()
    }

    @Test
    fun multilineDraftUsesTheEntireRow() = runDesktopComposeUiTest(width = WINDOW_WIDTH, height = WINDOW_HEIGHT) {
        val draft = "The first line spans the whole prompt, not just the gap between buttons.\nSecond line"
        show(ChatComposerUiState(text = draft, canSend = true))
        snapshot("compact-multiline.png")
        checkStackedRows()
        checkEdgeToEdge()
    }

    @Test
    fun compactExpandedBarIsFlushAndOnlyItsImageKeepsTheScreenGutter() = runDesktopComposeUiTest(
        width = WINDOW_WIDTH,
        height = WINDOW_HEIGHT,
    ) {
        show(ChatComposerUiState(canSend = true, attachments = kotlinx.collections.immutable.persistentListOf(image())))
        waitUntilExactlyOneExists(hasContentDescription("Preview attachment"), timeoutMillis = 5_000)

        val reference = onNodeWithTag(GUTTER_REFERENCE).getBoundsInRoot()
        val firstImage = onNodeWithContentDescription("Preview attachment", useUnmergedTree = true).getBoundsInRoot()
        assertEquals(px(reference.left), px(firstImage.left), "the first image starts at the phone screen gutter")
        checkStackedRows()
        checkEdgeToEdge()
        snapshot("compact-expanded-image.png")
    }

    private fun ComposeUiTest.checkStackedRows() {
        val field = onNodeWithTag(ComposerTestTags.INPUT).fetchSemanticsNode().boundsInRoot
        val controls = onNodeWithTag(ComposerTestTags.CONTROLS).fetchSemanticsNode().boundsInRoot
        assertTrue(field.bottom <= controls.top)
        assertEquals(controls.left, field.left)
        assertEquals(controls.right, field.right)
    }

    private fun ComposeUiTest.checkEdgeToEdge() {
        val frame = onNodeWithTag(FRAME).fetchSemanticsNode().boundsInRoot
        val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR).fetchSemanticsNode().boundsInRoot
        assertEquals(frame.left, bar.left)
        assertEquals(frame.right, bar.right)
    }

    private fun androidx.compose.ui.test.ComposeUiTest.show(composer: ChatComposerUiState) {
        setContent {
            CompositionLocalProvider(
                LocalLettaHost provides LettaHost.Touch,
                LocalDensity provides Density(PIXEL_9_DENSITY),
            ) {
                MaterialTheme {
                    Box(
                        Modifier
                            .width(PHONE_WIDTH)
                            .background(MaterialTheme.colorScheme.background)
                            .testTag(FRAME),
                    ) {
                        Box(
                            Modifier
                                .padding(start = lettaPageGutter(wide = false))
                                .size(1.dp)
                                .testTag(GUTTER_REFERENCE),
                        )
                        ChatComposerPanel(
                            inputs = ComposerInputs(
                                composer = composer,
                                actions = RecordingChatActions(),
                                inChat = true,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.px(value: androidx.compose.ui.unit.Dp): Int =
        with(density) { value.toPx().roundToInt() }

    private fun androidx.compose.ui.test.ComposeUiTest.snapshot(name: String) {
        val output = File("build/chat-prompt-alignment-snapshots").apply { mkdirs() }.resolve(name)
        ImageIO.write(onNodeWithTag(FRAME).captureToImage().toAwtImage(), "png", output)
        assertEquals(true, output.isFile, "writes $output")
    }

    private fun image(): MessageContentPart.Image {
        val bitmap = BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB)
        bitmap.createGraphics().apply {
            color = Color(36, 112, 216)
            fillRect(0, 0, bitmap.width, bitmap.height)
            dispose()
        }
        val bytes = ByteArrayOutputStream().use { out -> ImageIO.write(bitmap, "png", out); out.toByteArray() }
        return MessageContentPart.Image(Base64.encode(bytes), "image/png")
    }

    private companion object {
        const val FRAME = "compact-composer-frame"
        const val GUTTER_REFERENCE = "screen-gutter-reference"
        const val WINDOW_WIDTH = 1280
        const val WINDOW_HEIGHT = 1200
        val PHONE_WIDTH = 360.dp
        const val PIXEL_9_DENSITY = 3f
    }
}
