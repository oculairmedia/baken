package com.letta.mobile.data.mailbox

import com.letta.mobile.data.mailbox.storage.FileAgentMailboxStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentMailboxStoreTest {
    @Test
    fun storePersistsAndExactReplayIsIdempotent() {
        val directory = Files.createTempDirectory("agent-mailbox").toFile()
        val message = message()

        assertTrue(store(directory).store(message))
        assertTrue(store(directory).store(message))

        val restored = store(directory).list(MailboxParticipant("recipient"), "inbox")
        assertEquals(1, restored.size)
        assertEquals(1, restored.single().seq)
        assertEquals("delivered", restored.single().state)
    }

    @Test
    fun conflictingReuseIsRejectedWithoutChangingStoredMessage() {
        val store = store()
        assertTrue(store.store(message()))
        assertFalse(store.store(message(body = "different")))

        assertEquals("hello", store.read(
            MailboxParticipant("recipient"),
            MailboxMessageId("message-1"),
            MailboxParticipant("sender"),
        )?.body)
    }

    @Test
    fun participantsCanReadAndRecipientAloneCanClaimIdempotently() {
        val store = store()
        assertTrue(store.store(message()))

        assertNotNull(store.read(MailboxParticipant("sender"), MailboxMessageId("message-1"), MailboxParticipant("sender")))
        assertNull(store.read(MailboxParticipant("outsider"), MailboxMessageId("message-1"), MailboxParticipant("sender")))
        assertFalse(store.claim(
            MailboxParticipant("sender"),
            MailboxMessageId("message-1"),
            MailboxParticipant("sender"),
            MailboxContextId("conversation-1"),
        ))
        assertEquals("recipient", store.recipientOf(MailboxMessageId("message-1"), MailboxParticipant("sender")))
        assertNull(store.recipientOf(MailboxMessageId("message-1"), MailboxParticipant("other-sender")))
        assertTrue(store.claim(
            MailboxParticipant("recipient"),
            MailboxMessageId("message-1"),
            MailboxParticipant("sender"),
            MailboxContextId("conversation-1"),
        ))
        assertTrue(store.claim(
            MailboxParticipant("recipient"),
            MailboxMessageId("message-1"),
            MailboxParticipant("sender"),
            MailboxContextId("conversation-1"),
        ))
        assertFalse(store.claim(
            MailboxParticipant("recipient"),
            MailboxMessageId("message-1"),
            MailboxParticipant("sender"),
            MailboxContextId("conversation-2"),
        ))
        assertEquals("conversation-1", store.read(
            MailboxParticipant("recipient"),
            MailboxMessageId("message-1"),
            MailboxParticipant("sender"),
        )?.handlingConversationId)
    }

    @Test
    fun repliesRetainOriginalThreadAndRequireParticipants() {
        val store = store()
        assertTrue(store.store(message()))

        assertFalse(store.reply(message(from = "outsider", to = "recipient", id = "reply-1"), "message-1"))
        assertTrue(store.reply(message(from = "recipient", to = "sender", id = "reply-1"), "message-1"))
        assertTrue(store.reply(message(from = "recipient", to = "sender", id = "reply-1"), "message-1"))

        val reply = store.read(MailboxParticipant("sender"), MailboxMessageId("reply-1"), MailboxParticipant("recipient"))
        assertEquals("message-1", reply?.threadId)
        assertEquals("message-1", reply?.replyTo)
        assertTrue(store.list(MailboxParticipant("sender"), "awaiting").isEmpty())
    }

    @Test
    fun inboundReplyRetainsVerifiedLineageAndRejectsConflicts() {
        val store = store()
        assertTrue(store.store(message()))
        val reply = message(from = "recipient", to = "sender", id = "reply-1")
            .copy(replyTo = "message-1", threadId = "message-1")
        assertTrue(store.store(reply))
        assertFalse(store.store(reply.copy(msgId = "reply-2", threadId = "other-thread")))
        assertFalse(store.store(reply.copy(body = "different")))
    }

    @Test
    fun awaitingContainsSentMessagesWithoutReplies() {
        val store = store()
        assertTrue(store.store(message()))

        assertEquals(listOf("message-1"), store.list(MailboxParticipant("sender"), "awaiting").map { it.msgId })
        assertTrue(store.list(MailboxParticipant("recipient"), "awaiting").isEmpty())
    }

    @Test
    fun listIsAuthorizedNewestFirstAndBounded() {
        val store = store()
        repeat(101) { index -> assertTrue(store.store(message(id = "message-$index", ts = index.toLong()))) }

        val items = store.list(MailboxParticipant("recipient"), "inbox", limit = 100)
        assertEquals(100, items.size)
        assertEquals("message-100", items.first().msgId)
        assertEquals("message-1", items.last().msgId)
        assertEquals(0, store.list(MailboxParticipant("outsider"), "inbox").size)
    }

    private fun store(directory: java.io.File = Files.createTempDirectory("agent-mailbox").toFile()): AgentMailboxStore =
        FileAgentMailboxStore(directory)

    private fun message(
        from: String = "sender",
        to: String = "recipient",
        id: String = "message-1",
        body: String = "hello",
        ts: Long = 1L,
    ) = MailboxInboundMessage(id, from, to, body, ts)
}
