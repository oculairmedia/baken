package com.letta.mobile.ui.chat.voice

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceErrorTextsTest {
    @Test fun unavailableConversationHasAnActionableMessage() = runTest {
        val code = HostVoiceErrorCode.fromWire("voice.context_unavailable").voiceCode
        assertEquals(VoiceErrorCode.NOT_DELIVERED, code)
        assertEquals(
            "Voice couldn't load the conversation or deliver your message. Try again.",
            getString(voiceErrorText(code)),
        )
    }
}
