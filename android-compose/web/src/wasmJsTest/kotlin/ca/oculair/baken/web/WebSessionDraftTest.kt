package ca.oculair.baken.web

import ca.oculair.baken.data.chat.runtime.ChatComposerState
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.model.LettaConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class WebSessionDraftTest {
    @Test
    fun unrelatedSettingsKeepTextButChangingCredentialsDropsIt() {
        val initial = LettaConfig("default", LettaConfig.Mode.SELF_HOSTED, "wss://example.test", "one")
        val config = WebBackend(initial).config
        val key = config.sessionKey
        val old = config.drafts
        old.value = ChatSessionState(composer = ChatComposerState(text = "private"))
        config.value = initial.copy(localModelPath = "new")
        assertEquals("private", config.drafts.value.composer.text)
        assertEquals(key, config.sessionKey)
        config.value = initial.copy(accessToken = "two")
        assertNotEquals(key, config.sessionKey)
        assertEquals(ChatSessionState(), config.drafts.value)
        config.value = initial
        assertEquals(ChatSessionState(), config.drafts.value)
    }
}
