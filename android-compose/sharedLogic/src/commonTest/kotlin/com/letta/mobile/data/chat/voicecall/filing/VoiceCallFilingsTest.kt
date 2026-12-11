package com.letta.mobile.data.chat.voicecall.filing

import com.letta.mobile.data.chat.voicecall.VoiceCallRecord
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.UiMessage
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The filed-call status of a conversation outlives the conversation being on screen, and never outlives its turn. */
class VoiceCallFilingsTest {
    private var clock = Instant.parse("2026-12-10T23:32:06Z")
    private val filings = VoiceCallFilings(2.minutes) { clock }

    private val convA = ConversationId("conv-a")
    private val convB = ConversationId("conv-b")

    private val call = VoiceCallRecord("call-1", clock, clock, emptyList())
    private val entry = UiMessage(id = "entry", role = "user", content = "", timestamp = "t", voiceCall = call)
    private val ack = UiMessage(id = "ack", role = "assistant", content = "Noted.", timestamp = "t")
    private val prompt = UiMessage(id = "prompt", role = "user", content = "Hello", timestamp = "t")
    private val reply = UiMessage(id = "reply", role = "assistant", content = "Hi!", timestamp = "t")

    @Test
    fun aFiledCallIsRememberedForAConversationNoLongerShown() {
        filings.observe(convA, listOf(entry, ack))
        assertTrue(filings.consume(convA))
        assertFalse(filings.consume(convB), "another conversation filed nothing")
    }

    @Test
    fun aTurnIsJudgedOnce() {
        filings.observe(convA, listOf(entry))
        assertTrue(filings.consume(convA))
        assertFalse(filings.consume(convA), "the next completion is a new turn")
    }

    @Test
    fun aLaterRealTurnReplacesTheStatus() {
        filings.observe(convA, listOf(entry, ack))
        filings.observe(convA, listOf(entry, ack, prompt, reply))
        assertFalse(filings.consume(convA))
    }

    @Test
    fun aStaleStatusIsNotTrusted() {
        filings.observe(convA, listOf(entry, ack))
        clock += 3.minutes
        assertFalse(filings.consume(convA), "a status older than any acknowledgement turn announces rather than hides")
    }

    @Test
    fun noRowsSayNothingNew() {
        filings.observe(convA, listOf(entry))
        filings.observe(convA, emptyList())
        assertTrue(filings.consume(convA))
    }
}
