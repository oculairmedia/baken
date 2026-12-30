@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.desktop.chat

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test

class DesktopDraftUiTest {
    @Test
    fun twoChatComposerRoundTrip() = runComposeUiTest {
        val chats = listOf("one", "two").map {
            DesktopConversationSummary(it, it, "agent", "now", "preview")
        }
        var surface by mutableStateOf(DesktopChatSurfaceState(
            conversations = chats, selectedConversationId = "one", messagesByConversationId = emptyMap(),
            composerText = "", isSending = false, backendLabel = "local", sessionGraphId = 1L,
        ))
        setContent { BasicTextField(surface.composerText, { text -> surface = surface.withComposerText(text) }) }
        val field = onNode(hasSetTextAction())
        field.performTextInput("first")
        runOnIdle { surface = surface.selectConversation("two") }
        field.assertTextEquals("").performTextInput("second")
        runOnIdle { surface = surface.selectConversation("one") }
        field.assertTextEquals("first")
        runOnIdle { surface = surface.selectConversation("two") }
        field.assertTextEquals("second")
    }
}
