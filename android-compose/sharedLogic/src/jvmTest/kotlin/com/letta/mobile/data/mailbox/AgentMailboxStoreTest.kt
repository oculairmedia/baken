package com.letta.mobile.data.mailbox

import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.AgentId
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

        val restored = store(directory).list(AgentId("recipient"), "inbox")
        assertEquals(1, restored.size)
        assertEquals(1, restored.single().seq)
        assertEquals("delivered", restored.single().state)
    }

    @Test
    fun conflictingReuseIsRejectedWithoutChangingStoredMessage() {
        val store = store()
        assertTrue(store.store(message()))
        assertFalse(store.store(message(body = "different")))

        assertEquals("hello", store.read(AgentId("recipient"), MessageId("message-1"), AgentId("sender"))?.body)
    }

    @Test
    fun participantsCanReadAndRecipientAloneCanClaimIdempotently() {
        val store = store()
        assertTrue(store.store(message()))

        assertNotNull(store.read(AgentId("sender"), MessageId("message-1"), AgentId("sender")))
        assertNull(store.read(AgentId("outsider"), MessageId("message-1"), AgentId("sender")))
        assertFalse(store.claim(AgentId("sender"), MessageId("message-1"), AgentId("sender"), ConversationId("conversation-1")))
        assertEquals("recipient", store.recipientOf(MessageId("message-1"), AgentId("sender")))
        assertNull(store.recipientOf(MessageId("message-1"), AgentId("other-sender")))
        assertTrue(store.claim(AgentId("recipient"), MessageId("message-1"), AgentId("sender"), ConversationId("conversation-1")))
        assertTrue(store.claim(AgentId("recipient"), MessageId("message-1"), AgentId("sender"), ConversationId("conversation-1")))
        assertFalse(store.claim(AgentId("recipient"), MessageId("message-1"), AgentId("sender"), ConversationId("conversation-2")))
        assertEquals("conversation-1", store.read(AgentId("recipient"), MessageId("message-1"), AgentId("sender"))?.handlingConversationId)
    }

    @Test
    fun repliesRetainOriginalThreadAndRequireParticipants() {
        val store = store()
        assertTrue(store.store(message()))

        assertFalse(store.reply(message(from = "outsider", to = "recipient", id = "reply-1"), "message-1"))
        assertTrue(store.reply(message(from = "recipient", to = "sender", id = "reply-1"), "message-1"))
        assertTrue(store.reply(message(from = "recipient", to = "sender", id = "reply-1"), "message-1"))

        val reply = store.read(AgentId("sender"), MessageId("reply-1"), AgentId("recipient"))
        assertEquals("message-1", reply?.threadId)
        assertEquals("message-1", reply?.replyTo)
        assertTrue(store.list(AgentId("sender"), "awaiting").isEmpty())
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

        assertEquals(listOf("message-1"), store.list(AgentId("sender"), "awaiting").map { it.msgId })
        assertTrue(store.list(AgentId("recipient"), "awaiting").isEmpty())
    }

    @Test
    fun listIsAuthorizedNewestFirstAndBounded() {
        val store = store()
        repeat(101) { index -> assertTrue(store.store(message(id = "message-$index", ts = index.toLong()))) }

        val items = store.list(AgentId("recipient"), "inbox", limit = 100)
        assertEquals(100, items.size)
        assertEquals("message-100", items.first().msgId)
        assertEquals("message-1", items.last().msgId)
        assertEquals(0, store.list(AgentId("outsider"), "inbox").size)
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
