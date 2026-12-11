package com.letta.mobile.data.controller.node.iroh.feed

import com.letta.mobile.data.chat.voicecall.VoiceCallFixtures
import com.letta.mobile.data.controller.node.iroh.feed.reply.SettledJournalReply
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The host's "agent replied" push is not sent for a turn that only filed a live voice call. */
class VoiceCallReplyPushTest : FeedJournalTestBase() {
    private fun entry() = buildJsonObject {
        put("message_type", "user_message")
        put("content", VoiceCallFixtures.entry())
    }.toString()

    private fun assistant(text: String) = buildJsonObject {
        put("message_type", "assistant_message")
        put("logical_message_id", "lm-ack")
        put("content", text)
    }.toString()

    private fun settle(vararg deltas: String): List<SettledJournalReply> {
        val journal = start(directory())
        val received = mutableListOf<SettledJournalReply>()
        journal.onSettledReply = { _, reply -> received += reply }
        journal.writerFor(Conv.default, TurnName("voice-call-${VoiceCallFixtures.CALL_ID}")).also { writer ->
            deltas.forEach(writer::append)
            writer.append(Delta.stopReason().json)
            writer.close(true)
        }
        return received
    }

    @Test
    fun aBareAcknowledgementSendsNoPush() {
        assertTrue(settle(entry(), assistant("Noted.")).isEmpty())
    }

    @Test
    fun aSubstantiveAnswerToACallStillPushes() {
        val text = "Noted, and I set your dentist reminder for noon tomorrow."
        assertEquals(listOf(text), settle(entry(), assistant(text)).map { it.preview })
    }

    @Test
    fun aLongReplyIsNotMistakenForABareAcknowledgement() {
        // 50 characters: cut at 41 and then trimmed it reads as 40, the longest a bare acknowledgement may be.
        val text = "Noted, and I booked the dentist for noon tomorrow."
        assertEquals(listOf(text), settle(entry(), assistant(text)).map { it.preview })
        assertEquals(listOf(text), settle(entry(), assistant("   $text")).map { it.preview.trim() })
    }

    @Test
    fun anOrdinaryNotedReplyToThePersonStillPushes() {
        val prompt = buildJsonObject {
            put("message_type", "user_message")
            put("content", "Just say noted")
        }.toString()
        assertEquals(listOf("Noted."), settle(prompt, assistant("Noted.")).map { it.preview })
    }
}
