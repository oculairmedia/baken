package ca.oculair.baken.ui.chat.surface

import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.surface.timeline.ChatTimelinePhase
import ca.oculair.baken.ui.chat.surface.timeline.chatTimelineEmptyPhaseOf
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatOpenErrorTest {
    private val composer = ChatComposerUiState(text = "draft")
    private val loaded = ChatUiState(messages = persistentListOf(UiMessage("1", "user", "hello", "2026-12-01T00:00:00Z")))

    @Test
    fun offlineKeepsChatAndDraft() {
        val state = loaded.copy(conversationState = ConversationState.Error("Backend offline"))
        assertFalse(missingChat(state.conversationState))
        assertEquals("hello", state.messages.single().content)
        assertEquals("draft", composer.text)
    }

    @Test
    fun reloadFailureKeepsChatAndDraft() {
        val state = loaded.copy(conversationState = ConversationState.Error("timeout"))
        assertFalse(missingChat(state.conversationState))
        assertEquals("hello", state.messages.single().content)
        assertEquals("draft", composer.text)
    }

    @Test
    fun knownOwnerMissingChatReplacesComposer() {
        assertTrue(missingChat(ConversationState.Error("Gone", notFound = true)))
        assertFalse(missingChat(ConversationState.Error("Conversation old not found")))
    }

    @Test
    fun emptyExistingChat() {
        assertTrue(welcome(ConversationState.Ready("empty")))
    }

    @Test
    fun newChat() {
        assertTrue(welcome(ConversationState.NoConversation))
    }

    private fun welcome(conversation: ConversationState): Boolean {
        val state = ChatUiState(conversationState = conversation, isLoadingMessages = false)
        val phase = chatTimelineEmptyPhaseOf(state, canSendStarterPrompts = true)
        return !missingChat(conversation) && phase is ChatTimelinePhase.Empty && phase.showWelcome
    }
}
