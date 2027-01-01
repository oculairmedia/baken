@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.timeline.rememberThinkingSweep
import ca.oculair.baken.ui.theme.LocalDecorationActive
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatDecorationTest {
    /** The background shows streamed text in steps, never loses the newest, and the return shows it at once. */
    @Test
    fun streamedTextStillArrivesInTheBackground() = runComposeUiTest {
        mainClock.autoAdvance = false
        val active = mutableStateOf(false)
        val message = UiMessage(id = "a", role = "assistant", content = "First", timestamp = "2026-09-30T18:02:00Z")
        val state = ChatUiState(
            conversationState = ConversationState.Ready("conv-1"), isLoadingMessages = false,
            messages = persistentListOf(message), isAgentTyping = true, isStreaming = true,
        )
        val port = ChatSurfaceUiTest.TestPort(state)
        fun stream(text: String) {
            port.ui.value = state.copy(messages = persistentListOf(message.copy(content = text)))
        }
        setContent {
            CompositionLocalProvider(LocalDecorationActive provides active.value) {
                MaterialTheme {
                    ChatSurface(port = port, presentation = ChatSurfacePresentation.ChatFirst, onIntent = {}, host = ChatSurfaceHost())
                }
            }
        }
        mainClock.advanceTimeBy(1_000)
        stream("Second")
        mainClock.advanceTimeBy(64)
        stream("Third")
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Third", substring = true).assertExists()
        stream("Fourth")
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Fourth", substring = true).assertExists()
        stream("Fifth")
        active.value = true
        mainClock.advanceTimeBy(128)
        onNodeWithText("Fifth", substring = true).assertExists()
    }

    @Test
    fun runningChatPausesSweepButStillShowsIncomingText() = runComposeUiTest {
        mainClock.autoAdvance = false
        val active = mutableStateOf(true)
        val reduced = mutableStateOf(false)
        val message = UiMessage(id = "a", role = "assistant", content = "First", timestamp = "2026-09-30T18:02:00Z")
        val state = ChatUiState(
            conversationState = ConversationState.Ready("conv-1"), isLoadingMessages = false,
            messages = persistentListOf(message), isAgentTyping = true,
        )
        val port = ChatSurfaceUiTest.TestPort(state)
        var sweep: (() -> Float)? = null
        setContent {
            CompositionLocalProvider(LocalDecorationActive provides active.value, LocalReducedMotion provides reduced.value) {
                sweep = rememberThinkingSweep()
                MaterialTheme {
                    ChatSurface(port = port, presentation = ChatSurfacePresentation.ChatFirst, onIntent = {}, host = ChatSurfaceHost())
                }
            }
        }
        mainClock.advanceTimeBy(512)
        val phase = checkNotNull(sweep)
        assertTrue(phase() > 0f)
        active.value = false
        mainClock.advanceTimeBy(64)
        assertNull(sweep)
        val frozen = phase()
        port.ui.value = state.copy(messages = persistentListOf(message.copy(content = "Incoming text")))
        mainClock.advanceTimeBy(512)
        onNodeWithText("Incoming text", substring = true).assertExists()
        mainClock.advanceTimeBy(10_000)
        assertEquals(frozen, phase())
        active.value = true
        mainClock.advanceTimeBy(96)
        assertTrue(phase() > frozen && phase() - frozen < 0.05f)
        reduced.value = true
        mainClock.advanceTimeBy(64)
        assertNull(sweep)
    }
}
