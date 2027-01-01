package ca.oculair.baken.ui.chat.surface

import ca.oculair.baken.ui.chat.render.ConversationState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChatOpenErrorTest {
    @Test
    fun knownOwnerMissingChat() {
        val reply = ConversationState.Error("app_server_error: message.list failed: Conversation old not found")
        assertEquals(true, missingChat(reply))
    }

    @Test
    fun emptyExistingChat() {
        assertNull(missingChat(ConversationState.Ready("empty")))
    }

    @Test
    fun newChat() {
        assertNull(missingChat(ConversationState.NoConversation))
    }

    @Test
    fun failedThenRetried() {
        assertEquals(false, missingChat(ConversationState.Error("timeout")))
        assertNull(missingChat(ConversationState.Ready("recovered")))
    }
}
