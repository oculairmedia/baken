package com.letta.mobile.data.chat.conversations

import com.letta.mobile.data.messaging.AgentMessageDeliveryState
import com.letta.mobile.data.messaging.AgentMessageDirection
import com.letta.mobile.data.messaging.AgentMessageProvenance
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals

class ConversationReadCursorsTest {
    private val conversation = ConversationId("inbox")
    private val provenance = AgentMessageProvenance(
        AgentMessageDirection.INBOUND, "sender", "recipient", msgId = "wire", deliveryState = AgentMessageDeliveryState.RECEIVER_CONFIRMED,
    )
    private fun incoming(key: String, timestamp: String) =
        UiMessage(key, "user", "Hello", timestamp, agentMessageProvenance = provenance.copy(msgId = key))

    @Test
    fun openingMarksPreviouslyObservedIdentityAtTheSameTimestamp() {
        val reads = ConversationReadCursors(InMemorySecureSettingsStore(), "one")
        val first = incoming("wire", "2026-11-02T12:00:00Z")
        val replay = first.copy(id = "server-id", agentMessageProvenance = null)
        assertEquals(1, reads.unread(conversation, listOf(first)))
        assertEquals(1, reads.unread(conversation, listOf(replay)))
        reads.markRead(conversation, listOf(replay))
        assertEquals(0, reads.unread(conversation, listOf(replay)))
        assertEquals(0, reads.unread(conversation, listOf(first)))
    }

    @Test
    fun unreadCountsOnlyNewInboxItemsAndPersistsTheReadCursorPerBackend() {
        val store = InMemorySecureSettingsStore()
        val reads = ConversationReadCursors(store, "one")
        val first = incoming("one", "2026-11-02T12:00:00Z")
        val second = incoming("two", "2026-11-02T12:00:00Z")
        val newer = incoming("three", "2026-11-02T12:01:00Z")
        assertEquals(1, reads.unread(conversation, listOf(first, first, first.copy(id = "assistant", role = "assistant"))))
        assertEquals(
            1, reads.unread(conversation, listOf(first.copy(id = "stored-server-id"))), "stream and history ids share one wire identity",
        )
        reads.markRead(conversation, listOf(first))
        val reopened = ConversationReadCursors(store, "one")
        assertEquals(0, reopened.unread(conversation, listOf(first)))
        assertEquals(2, reopened.unread(conversation, listOf(first, second, newer)))
        assertEquals(2, reopened.unread(conversation, listOf(newer)), "resident timeline eviction cannot erase unread items")
        reopened.markRead(conversation, listOf(newer))
        reopened.markRead(conversation, listOf(first))
        assertEquals(0, reopened.unread(conversation, listOf(first, second, newer)))
        assertEquals(1, ConversationReadCursors(store, "two").unread(conversation, listOf(first)))
    }
}
