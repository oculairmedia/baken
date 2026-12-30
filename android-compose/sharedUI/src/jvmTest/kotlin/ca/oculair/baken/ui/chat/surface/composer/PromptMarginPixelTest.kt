@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.ChatSurfaceAppearance
import ca.oculair.baken.ui.chat.surface.timeline.ChatTimeline
import ca.oculair.baken.ui.chat.surface.timeline.rows.ChatRowTestTags
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.node.control.ExecutionPickerState
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.shell.execution.ExecutionCopy
import ca.oculair.baken.ui.shell.execution.ExecutionPickerContent
import ca.oculair.baken.ui.shell.execution.ExecutionPickerControls
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.collections.immutable.persistentListOf

class PromptMarginPixelTest {
    @Test
    fun phoneComposerHasBreathingRoomAndAlignsWithWrappedReplyAndTime() = runDesktopComposeUiTest(width = 390, height = 800) {
        val reply = "A wrapped assistant response should start on the same margin as the time and the focused prompt."
        val state = ChatUiState(
            conversationState = ConversationState.Ready("chat"), isLoadingMessages = false,
            messages = persistentListOf(UiMessage(id = "reply", role = "assistant", content = reply, timestamp = "2026-12-21T22:48:00Z")),
        )
        val actions = RecordingChatActions()
        setContent {
            SharedMaterialTheme(darkTheme = true) {
                CompositionLocalProvider(LocalLettaHost provides LettaHost.Touch) {
                    Column {
                        ChatTimeline(state, null, actions, ChatSurfaceCapabilities.Default, ChatSurfaceHost(), ChatSurfaceAppearance(),
                            modifier = Modifier.height(400.dp))
                        ChatComposerPanel(ComposerInputs(ChatComposerUiState(canSend = true), actions, inChat = true))
                    }
                }
            }
        }
        waitForIdle()
        val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR)
        assertEquals(72f, bar.fetchSemanticsNode().boundsInRoot.height)
        onNodeWithTag(ComposerTestTags.INPUT).performClick()
        waitForIdle()
        // The line's own leading is the room above the text; the open bar adds none (Emmanuel, 2026-12-30).
        assertEquals(104f, bar.fetchSemanticsNode().boundsInRoot.height)
        val body = onNodeWithTag(ChatRowTestTags.AGENT_TEXT, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(body.height > 32f)
        assertEquals(16f, body.left)
        assertEquals(body.left, onNodeWithTag(ChatRowTestTags.CLOCK, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left)
        assertEquals(body.left, onNodeWithText("Steer or ask", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left)
    }

    @Test
    fun pixel9() = compareEdges(1280, 3f)

    @Test
    fun fractionalDensity() = compareEdges(703, 1.65f)

    private fun compareEdges(width: Int, densityScale: Float) = runDesktopComposeUiTest(width = width, height = 1600) {
        val state = ExecutionPickerState(AgentId("test"), false, false, emptyList(), null, placementUnknown = true)
        val composer = ChatComposerUiState(attachments = persistentListOf(marker()))
        setContent {
            SharedMaterialTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalLettaHost provides LettaHost(input = LettaInput.Touch),
                    LocalDensity provides Density(densityScale),
                ) {
                    Column(Modifier.fillMaxWidth().testTag("pixel-reference")) {
                        ExecutionPickerContent(state, ExecutionPickerControls(choose = { _, _ -> }))
                        ChatComposerPanel(ComposerInputs(composer, RecordingChatActions(), inChat = true))
                    }
                }
            }
        }
        waitUntilExactlyOneExists(hasContentDescription("Preview attachment"), timeoutMillis = 5000)
        waitForIdle()
        val title = onNodeWithText(ExecutionCopy.TITLE).fetchSemanticsNode().boundsInRoot
        val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR).fetchSemanticsNode().boundsInRoot
        val frame = onNodeWithTag("pixel-reference").captureToImage().toAwtImage()
        val out = File("build/reports/prompt-reference").apply { mkdirs() }
        ImageIO.write(frame, "png", out.resolve("$width.png"))
        val left = (0 until frame.width).first { x -> (0 until frame.height).any { y -> frame.getRGB(x, y) == MARKER } }
        assertEquals(title.left.toInt(), left, "visible bitmap edge against the real panel title")
        val field = onNodeWithTag(ComposerTestTags.INPUT).fetchSemanticsNode().boundsInRoot
        val controls = onNodeWithTag(ComposerTestTags.CONTROLS).fetchSemanticsNode().boundsInRoot
        assertEquals(title.left, field.left, "expanded text uses the same margin as the attachment and title")
        assertEquals(controls.left, field.left, "no leading button slot in the expanded field")
        assertEquals(controls.right, field.right, "no trailing button slot in the expanded field")
        assertEquals(0f, bar.left)
        assertEquals(width.toFloat(), bar.right)
    }

    private fun marker(): MessageContentPart.Image {
        val image = BufferedImage(160, 96, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 160, 96, IntArray(160 * 96) { MARKER }, 0, 160)
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return MessageContentPart.Image(Base64.encode(out.toByteArray()), "image/png")
    }

    private companion object {
        const val MARKER = -16711936
    }
}
