@file:OptIn(ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextRange
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.setPointerContent
import dev.nucleusframework.application.contextmenu.NativeContextMenuProvider
import dev.nucleusframework.core.runtime.Platform
import java.awt.datatransfer.StringSelection
import kotlin.test.Test
import kotlin.test.assertEquals

private const val CLIPBOARD_READ_TIMEOUT_MS = 5_000L

class ComposerContextMenuUiTest {
    @Composable
    private fun DraftPanel(text: String, actions: RecordingChatActions) {
        val composer = ChatComposerUiState(
            text = text,
            canSend = true,
            model = ChatModelUiState(currentHandle = null, currentLabel = "Model"),
        )
        MaterialTheme { ChatComposerPanel(ComposerInputs(composer = composer, actions = actions)) }
    }

    /**
     * Right-click Paste reads the window's clipboard through the field's own text menu. Compose
     * enables the item only when that clipboard is backed by an AWT clipboard holding text.
     */
    @Test
    fun rightClickPastePutsClipboardTextInTheField() = runComposeUiTest {
        var text by mutableStateOf("")
        val actions = RecordingChatActions(onText = { text = it })
        val clipboard = menuClipboard("pasted")
        setPointerContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                DraftPanel(text, actions)
            }
        }
        onNodeWithTag(ComposerTestTags.INPUT).requestFocus().performMouseInput { rightClick() }
        onNodeWithText("Paste").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = CLIPBOARD_READ_TIMEOUT_MS) { text == "pasted" }
        onNodeWithTag(ComposerTestTags.INPUT).assertTextEquals("pasted")
    }

    @Test
    fun rightClickPasteReplacesOnlyTheSelectionAndKeepsEditing() = runComposeUiTest {
        var text by mutableStateOf("one old three")
        val actions = RecordingChatActions(onText = { text = it })
        val clipboard = menuClipboard("new words")
        setPointerContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                // Windows and Linux share the flyout click handler. A test scene has no HWND or AppKit menu.
                NativeContextMenuProvider(enabled = Platform.Current != Platform.MacOS) {
                    DraftPanel(text, actions)
                }
            }
        }
        val input = onNodeWithTag(ComposerTestTags.INPUT).requestFocus()
        input.performTextInputSelection(TextRange(4, 7))
        input.performMouseInput { rightClick() }
        runOnIdle { assertEquals("one old three", text) }
        onNodeWithText("Paste").assertIsEnabled().performMouseInput { click() }
        waitUntil(timeoutMillis = CLIPBOARD_READ_TIMEOUT_MS) { text == "one new words three" }
        input.assertIsFocused().assertTextEquals("one new words three")
        input.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange("one new words".length)),
        )
        runOnIdle {
            assertEquals(listOf("one new words three"), actions.texts)
            assertEquals(0, actions.count("send"))
            assertEquals(0, actions.count("sendText"))
        }
    }

    private fun menuClipboard(text: String): Clipboard = object : Clipboard {
        override val nativeClipboard = java.awt.datatransfer.Clipboard("test").apply {
            setContents(StringSelection(text), null)
        }
        override suspend fun getClipEntry(): ClipEntry = ClipEntry(nativeClipboard.getContents(null))
        override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
    }
}
