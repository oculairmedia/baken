package com.letta.mobile.data.transport.iroh

import com.letta.mobile.data.mailbox.MailboxParticipant
import com.letta.mobile.data.mailbox.MailboxMessageId
import com.letta.mobile.data.mailbox.MailboxContextId
import com.letta.mobile.data.mailbox.AgentMailboxStore
import com.letta.mobile.data.mailbox.MailItem
import com.letta.mobile.data.mailbox.MailboxInboundMessage
import com.letta.mobile.data.messaging.IrohAgentMessageRouter
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class A2aMailboxReceiverTest {
    @Test
    fun authenticatedDefaultMessageStoresDurablyWithoutDispatching() = runBlocking {
        val store = RecordingMailboxStore()
        var dispatched = 0
        val receiver = receiver(store) { _, _ ->
            dispatched++
            DeliveryOutcome(true)
        }

        val outcome = receiver.respond(message(), "sender")

        assertEquals(DeliveryOutcome(true, "mailbox_stored"), outcome)
        assertEquals(0, dispatched)
        assertEquals(listOf(MailboxInboundMessage("m", "sender", "target", "body", 1)), store.messages)
    }

    @Test
    fun unauthenticatedDefaultMessageDoesNotStoreOrDispatch() = runBlocking {
        val store = RecordingMailboxStore()
        val receiver = IrohAgentMessageReceiver(
            router = IrohAgentMessageRouter("target"),
            conversationsFor = { emptyList() },
            onDeliver = { _, _ -> error("must not dispatch") },
            authenticate = { _, _ -> false },
            mailboxStore = store,
        )

        assertEquals(DeliveryOutcome(false, "sender_not_authenticated"), receiver.respond(message(), "impostor"))
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun authenticatedDefaultMessageForMissingTargetDoesNotStoreOrDispatch() = runBlocking {
        val store = RecordingMailboxStore()
        val receiver = IrohAgentMessageReceiver(
            router = IrohAgentMessageRouter("target"),
            conversationsFor = { emptyList() },
            onDeliver = { _, _ -> error("must not dispatch") },
            authenticate = { _, _ -> true },
            targetExists = { false },
            mailboxStore = store,
        )

        assertEquals(DeliveryOutcome(false, "target_not_authorized"), receiver.respond(message(), "sender"))
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun storedDefaultMessageIsAcknowledgedAsPersistedAfterRestart() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory("a2a-mailbox-restart").toFile()
        try {
            val journal = File(directory, "receipts.json")
            val store = RecordingMailboxStore()
            assertEquals(DeliveryOutcome(true, "mailbox_stored"), receiver(store, journal = journal).respond(message(), "sender"))

            val restarted = receiver(store, journal = journal)
            assertEquals(DeliveryOutcome(true, "duplicate_persisted"), restarted.respond(message(), "sender"))
            val conflict = restarted.respond(message().copy(body = "changed"), "sender")
            assertEquals(DeliveryOutcome(false, "conflicting_replay"), conflict)
            assertEquals(1, store.messages.size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun explicitTargetAndInboxCannotBypassMailbox() = runBlocking {
        val store = RecordingMailboxStore()
        var dispatched = 0
        val receiver = receiver(store, conversations = listOf(conversation("thread"))) { _, decision ->
            dispatched++
            assertEquals("thread", (decision as IrohAgentMessageRouter.RoutingDecision.Deliver).conversationId)
            DeliveryOutcome(false, "application_input_accepted")
        }

        assertEquals("direct_chat_delivery_retired", receiver.respond(message(conversationId = "thread"), "sender").reason)
        assertEquals("direct_chat_delivery_retired", receiver.respond(message().copy(lane = "inbox"), "sender").reason)
        assertEquals(0, dispatched)
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun missingExplicitTargetDoesNotStoreOrDispatch() = runBlocking {
        val store = RecordingMailboxStore()
        val receiver = receiver(store)

        assertEquals("direct_chat_delivery_retired", receiver.respond(message(conversationId = "missing"), "sender").reason)
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun failedMailboxStorageReleasesReservationForRetryButRejectsPersistedReplay() = runBlocking {
        val store = FlakyMailboxStore()
        val receiver = receiver(store)

        assertEquals("mailbox_store_failure", receiver.respond(message(), "sender").reason)
        assertEquals(DeliveryOutcome(true, "mailbox_stored"), receiver.respond(message(), "sender"))
        assertEquals("duplicate_persisted", receiver.respond(message(), "sender").reason)
        assertEquals(2, store.attempts)
    }

    @Test
    fun mailboxObserverRunsOnlyAfterNewDurableAcceptanceAndCannotInvalidateAck() = runBlocking {
        val store = RecordingMailboxStore()
        val observed = mutableListOf<MailboxInboundMessage>()
        val receiver = IrohAgentMessageReceiver(
            router = IrohAgentMessageRouter("target"),
            conversationsFor = { emptyList() },
            onDeliver = { _, _ -> error("must not dispatch") },
            authenticate = { message, peer -> message.fromAgentId == peer },
            mailboxStore = store,
            onMailboxStored = { inbound ->
                observed += inbound
                error("observer failure")
            },
        )

        assertEquals(DeliveryOutcome(true, "mailbox_stored"), receiver.respond(message(), "sender"))
        assertEquals(listOf(MailboxInboundMessage("m", "sender", "target", "body", 1)), observed)
        assertEquals(DeliveryOutcome(true, "duplicate_persisted"), receiver.respond(message(), "sender"))
        assertEquals(1, observed.size)
    }

    private fun receiver(
        store: AgentMailboxStore,
        journal: File? = null,
        conversations: List<IrohAgentMessageRouter.ConversationState> = emptyList(),
        onDeliver: suspend (IrohAgentMessage, IrohAgentMessageRouter.RoutingDecision) -> DeliveryOutcome = { _, _ ->
            DeliveryOutcome(false, "application_input_accepted")
        },
    ) = IrohAgentMessageReceiver(
        router = IrohAgentMessageRouter("target"),
        conversationsFor = { conversations },
        onDeliver = onDeliver,
        authenticate = { message, peer -> message.fromAgentId == peer },
        mailboxStore = store,
        journalFile = journal,
    )

    private fun message(conversationId: String? = null) =
        IrohAgentMessage("sender", "target", "body", "m", 1, conversationId = conversationId)

    private fun conversation(id: String) = IrohAgentMessageRouter.ConversationState(
        com.letta.mobile.data.model.Conversation(
            com.letta.mobile.data.model.ConversationId(id),
            com.letta.mobile.data.model.AgentId("target"),
        ),
        busy = false,
    )

    private class FlakyMailboxStore : AgentMailboxStore {
        var attempts = 0

        override fun recipientOf(msgId: MailboxMessageId, fromAgentId: MailboxParticipant): String? = null

        private var saved: MailboxInboundMessage? = null
        override fun store(message: MailboxInboundMessage): Boolean {
            if (++attempts == 1) return false
            saved = message
            return true
        }
        override fun matchesStored(message: MailboxInboundMessage) = saved == message
        override fun reply(message: MailboxInboundMessage, replyTo: String): Boolean = error("Unexpected reply")
        override fun list(
            agentId: MailboxParticipant,
            folder: String,
            beforeSeq: Long?,
            limit: Int,
        ): List<MailItem> = emptyList()
        override fun read(
            agentId: MailboxParticipant,
            msgId: MailboxMessageId,
            fromAgentId: MailboxParticipant,
        ): MailItem? = null
        override fun claim(
            agentId: MailboxParticipant, msgId: MailboxMessageId, fromAgentId: MailboxParticipant,
            handlingConversationId: MailboxContextId,
        ): Boolean = false
    }

    private class RecordingMailboxStore : AgentMailboxStore {
        val messages = mutableListOf<MailboxInboundMessage>()
        override fun matchesStored(message: MailboxInboundMessage) = message in messages

        override fun recipientOf(msgId: MailboxMessageId, fromAgentId: MailboxParticipant): String? =
            messages.singleOrNull { it.msgId == msgId.value && it.fromAgentId == fromAgentId.value }?.toAgentId

        override fun store(message: MailboxInboundMessage): Boolean {
            messages += message
            return true
        }

        override fun reply(message: MailboxInboundMessage, replyTo: String): Boolean = error("Unexpected reply")
        override fun list(
            agentId: MailboxParticipant,
            folder: String,
            beforeSeq: Long?,
            limit: Int,
        ): List<MailItem> = emptyList()
        override fun read(
            agentId: MailboxParticipant,
            msgId: MailboxMessageId,
            fromAgentId: MailboxParticipant,
        ): MailItem? = null
        override fun claim(
            agentId: MailboxParticipant, msgId: MailboxMessageId, fromAgentId: MailboxParticipant,
            handlingConversationId: MailboxContextId,
        ): Boolean = false
    }
}
