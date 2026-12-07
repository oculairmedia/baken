package com.letta.mobile.data.controller.node.iroh.feed

import com.letta.mobile.data.controller.node.iroh.feed.reply.SettledJournalReply
import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.model.RunId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SettledJournalReplyTest : FeedJournalTestBase() {
    @Test
    fun settledReplyUsesTheCumulativeVisibleMessageAndTerminalRunId() {
        val journal = start(directory())
        val received = mutableListOf<Pair<JournalKey, SettledJournalReply>>()
        journal.onSettledReply = { key, reply -> received += key to reply }
        val writer = journal.writerFor(Conv.default, TurnName("turn-1"))
        writer.append(assistant("First"))
        writer.append(assistant("First and last"))
        writer.append(Delta("""{"message_type":"reasoning_message","reasoning":"private"}"""))
        writer.append(Delta("""{"message_type":"stop_reason","stop_reason":"end_turn","run_id":"run-1"}"""))

        // The real terminal in the journal counts even when the initiator did not receive it.
        writer.close(false)
        writer.close(true)

        val (key, reply) = received.single()
        assertEquals(Conv.default.key, key)
        assertEquals(MessageId("logical-42"), reply.messageId)
        assertEquals(RunId("run-1"), reply.runId)
        assertEquals("First and last", reply.preview)
    }

    @Test
    fun interruptedAndNonAssistantTurnsDoNotNotify() {
        val journal = start(directory())
        val received = mutableListOf<SettledJournalReply>()
        journal.onSettledReply = { _, reply -> received += reply }

        journal.writerFor(Conv.default, TurnName("interrupted")).also {
            it.append(assistant("The host lost this run"))
            it.close(false)
        }
        journal.writerFor(Conv.default, TurnName("silent")).also {
            it.append(Delta("""{"message_type":"user_message","content":"prompt"}"""))
            it.append(Delta.stopReason())
            it.close(true)
        }

        assertTrue(received.isEmpty())
    }

    @Test
    fun oversizedAssistantSnapshotsStillHaveABoundedPreview() {
        val journal = start(directory())
        val received = mutableListOf<SettledJournalReply>()
        journal.onSettledReply = { _, reply -> received += reply }
        val writer = journal.writerFor(Conv.default, TurnName("turn-1"))
        writer.append(assistant("🙂".repeat(50_000)))
        writer.close(true)

        val preview = received.single().preview
        assertTrue(preview.endsWith("…"))
        assertTrue(preview.encodeToByteArray().size <= 512)
    }

    @Test
    fun anUnstampedAssistantUsesTheUpstreamMessageId() {
        val journal = start(directory())
        val received = mutableListOf<SettledJournalReply>()
        journal.onSettledReply = { _, reply -> received += reply }
        val writer = journal.writerFor(Conv.default, TurnName("turn-1"))
        writer.append(Delta("""{"message_type":"assistant_message","id":"message-42","content":"A reply"}"""))
        writer.close(true)

        assertEquals(MessageId("message-42"), received.single().messageId)
    }

    private fun assistant(text: String) =
        Delta("""{"message_type":"assistant_message","logical_message_id":"logical-42","id":"message-42","content":"$text"}""")
}
