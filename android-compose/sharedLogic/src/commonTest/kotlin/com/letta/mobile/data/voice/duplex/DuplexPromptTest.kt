package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.responder.VoiceChatRow
import com.letta.mobile.data.voice.responder.VoiceRowKey
import com.letta.mobile.data.voice.responder.VoiceRowKind
import io.ktor.http.Url
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DuplexPromptTest {
    private var next = 0

    private fun row(kind: VoiceRowKind, text: String) = VoiceChatRow(VoiceRowKey("r${next++}"), kind, VoiceText(text))

    private fun user(text: String) = row(VoiceRowKind.USER, text)

    private fun assistant(text: String) = row(VoiceRowKind.ASSISTANT_TEXT, text)

    @Test
    fun thePromptIsPersonaThenAgentLineThenTheExcerptNewestLast() {
        val prompt = DuplexPrompt.build(
            "Ezra",
            listOf(user("hello"), row(VoiceRowKind.OTHER, "tool call {payload}"), assistant("hi there"), row(VoiceRowKind.ERROR, "boom"), user("what's up")),
        )
        assertTrue(prompt.startsWith(DuplexPrompt.PERSONA))
        assertTrue("You are the voice of Ezra" in prompt)
        assertTrue(prompt.endsWith("User: hello\nAssistant: hi there\nUser: what's up"), prompt)
        assertFalse("payload" in prompt, "tool rows never go in")
        assertFalse("boom" in prompt, "error rows never go in")
    }

    @Test
    fun theWholePromptStaysWithinTheServersBudgetDroppingTheOldestWholeMessages() {
        val rows = (0 until 60).map { i -> if (i % 2 == 0) user("question number $i " + "x".repeat(40)) else assistant("answer number $i " + "y".repeat(60)) }
        val prompt = DuplexPrompt.build("Ezra", rows)
        assertTrue(prompt.length <= DuplexPrompt.MAX_CHARS, "length ${prompt.length}")
        assertEquals(1_600, DuplexPrompt.MAX_CHARS)
        assertTrue(prompt.endsWith("answer number 59 " + "y".repeat(60)), "the newest message is last and whole")
        assertFalse("question number 0 " in prompt, "the oldest messages are dropped")
        val excerpt = prompt.substringAfter("Recent conversation:\n")
        assertTrue(excerpt.lines().all { it.startsWith("User: question number") || it.startsWith("Assistant: answer number") }, "cut on message boundaries")
    }

    @Test
    fun aSingleHugeNewestMessageKeepsItsEnd() {
        val prompt = DuplexPrompt.build(null, listOf(user("old"), assistant("start " + "z".repeat(5_000) + " the end")))
        assertTrue(prompt.length <= DuplexPrompt.MAX_CHARS)
        assertTrue(prompt.endsWith(" the end"))
        assertTrue("…" in prompt)
        assertFalse("User: old" in prompt)
        assertTrue("voice of the assistant" in prompt, "no agent name: a neutral line")
    }

    @Test
    fun theExcerptRespectsAnyRoom() {
        val rows = listOf(user("a".repeat(10)), assistant("b".repeat(10)))
        assertEquals("Assistant: bbbbbbbbbb", DuplexPrompt.excerpt(rows, 25))
        assertEquals("", DuplexPrompt.excerpt(rows, 0))
        assertEquals("User: aaaaaaaaaa\nAssistant: bbbbbbbbbb", DuplexPrompt.excerpt(rows, 100))
    }

    @Test
    fun theCallAddressCarriesThePromptDelegationAndTheVoice() {
        val url = Url(DuplexEndpointUrl("wss://alba.example:8443/api/chat").forCall("You are Alba & co?"))
        assertEquals("You are Alba & co?", url.parameters["text_prompt"])
        assertEquals("client", url.parameters["delegate"])
        assertEquals("alba.wav", url.parameters["voice_prompt"])
        val default = Url(DuplexEndpointUrl.DEFAULT.forCall("p"))
        assertEquals(listOf("alba.wav"), default.parameters.getAll("voice_prompt"))
        assertTrue(DuplexEndpointUrl.DEFAULT.valid)
        assertFalse(DuplexEndpointUrl("https://alba.example").valid)
    }
}
