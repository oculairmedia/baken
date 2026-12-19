package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.mailbox.MailboxParticipant
import ca.oculair.baken.data.mailbox.MailboxMessageId
import ca.oculair.baken.data.mailbox.MailboxContextId
import ca.oculair.baken.data.mailbox.AgentMailboxStore
import ca.oculair.baken.data.mailbox.MailItem
import ca.oculair.baken.data.mailbox.MailboxInboundMessage
import ca.oculair.baken.data.messaging.IrohAgentMessageRouter
import ca.oculair.baken.data.model.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class A2aMailboxReceiverTest {
    @Test
    fun authenticatedDefaultMessageStoresDurablyWithoutDispatching() = runBlocking {
        val store = RecordingMailboxStore()
        var dispatched = 0
        val receiver = store.receiver { _, _ ->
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

        receiver.deliveryRefusal = { error("an unauthenticated sender must not learn placement") }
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

        receiver.deliveryRefusal = { error("an unauthorized recipient must not expose placement") }
        assertEquals(DeliveryOutcome(false, "target_not_authorized"), receiver.respond(message(), "sender"))
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun aPlacementRefusalLeavesTheSameMessageIdFreeForRetry() = runBlocking {
        val store = RecordingMailboxStore()
        val observed = mutableListOf<MailboxInboundMessage>()
        val checked = mutableListOf<AgentId>()
        val receiver = store.receiver(onStored = { observed += it })
        val mail = message().copy(fromAgentId = "letta_sender", toAgentId = "letta_target")
        var reason: String? = "not_holder: agent lives on other"
        receiver.deliveryRefusal = { agent ->
            checked += agent
            reason
        }

        assertEquals(DeliveryOutcome(false, reason), receiver.respond(mail, mail.fromAgentId))
        assertTrue(store.messages.isEmpty())
        assertTrue(observed.isEmpty())
        reason = null
        assertEquals(DeliveryOutcome(true, "mailbox_stored"), receiver.respond(mail, mail.fromAgentId))
        assertEquals(List(4) { AgentId("target") }, checked)
        val stored = MailboxInboundMessage("m", "letta_sender", "target", "body", 1)
        assertEquals(listOf(stored), store.messages)
        assertEquals(listOf(store.messages.single()), observed)
        assertEquals(DeliveryOutcome(true, "duplicate_persisted"), receiver.respond(mail, mail.fromAgentId))
        val bare = mail.copy(toAgentId = "target")
        assertEquals(DeliveryOutcome(true, "duplicate_persisted"), receiver.respond(bare, mail.fromAgentId))
        val conflict = DeliveryOutcome(false, "conflicting_replay")
        assertEquals(conflict, receiver.respond(message(), "sender"))
        val cold = store.receiver(onStored = { observed += it })
        assertEquals(conflict, cold.respond(message(), "sender"))
        assertEquals(listOf(stored), store.messages)
        assertEquals(1, observed.size)
    }

    @Test
    fun legacyAliasReceiptIsVerifiedWithoutWritingOrWakingAgain() = runBlocking {
        val store = RecordingMailboxStore()
        val original = MailboxInboundMessage("m", "sender", "letta_target", "body", 1)
        store.store(original)
        val observed = mutableListOf<MailboxInboundMessage>()
        val first = store.receiver(onStored = { observed += it })
        val alias = message().copy(toAgentId = original.toAgentId)
        val conflict = DeliveryOutcome(false, "conflicting_replay")
        val duplicate = DeliveryOutcome(true, "duplicate_persisted")

        // Start with an empty routing journal, as after reservation expiry.
        assertEquals(conflict, first.respond(alias.copy(body = "changed"), "sender"))
        assertEquals(duplicate, first.respond(alias, "sender"))
        assertEquals(duplicate, first.respond(message(), "sender"))
        assertEquals(conflict, first.respond(alias.copy(ts = 2), "sender"))
        assertEquals(conflict, first.respond(alias.copy(toAgentId = "other"), "sender"))
        val nested = alias.copy(toAgentId = "letta_letta_target")
        assertEquals(DeliveryOutcome(false, "target_not_authorized"), first.respond(nested, "sender"))

        val restarted = store.receiver(onStored = { observed += it })
        assertEquals(conflict, restarted.respond(message().copy(fromAgentId = "letta_sender"), "letta_sender"))
        assertEquals(conflict, restarted.respond(message().copy(body = "changed"), "sender"))
        assertEquals(duplicate, restarted.respond(message(), "sender"))
        assertEquals(listOf(original), store.messages)
        assertTrue(observed.isEmpty())

        val accepted = DeliveryOutcome(true, "mailbox_stored")
        assertEquals(accepted, restarted.respond(alias.copy(fromAgentId = "other"), "other"))
        assertEquals(accepted, restarted.respond(alias.copy(msgId = "m2"), "sender"))
        assertEquals(listOf("other" to "m", "sender" to "m2"), observed.map { it.fromAgentId to it.msgId })
    }

    @Test
    fun losingPlacementDuringReservationReleasesTheMessageIdDurably() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory("mailbox-admission").toFile()
        try {
            val journal = File(directory, "receipts.json")
            val store = RecordingMailboxStore()
            val first = store.receiver(journal)
            val refusal = "not_holder: agent lives on other"
            first.deliveryRefusal = { if (journal.exists()) refusal else null }

            assertEquals(DeliveryOutcome(false, refusal), first.respond(message(), "sender"))
            assertTrue(store.messages.isEmpty())
            val restarted = store.receiver(journal)
            assertEquals(DeliveryOutcome(true, "mailbox_stored"), restarted.respond(message(), "sender"))
            assertEquals(1, store.messages.size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun losingSenderOrRecipientDuringReservedAdmissionPreventsStorageAndAllowsRetry() = runBlocking {
        for (reason in listOf("sender_not_authenticated", "target_not_authorized")) {
            val store = RecordingMailboxStore()
            val observed = mutableListOf<MailboxInboundMessage>()
            var revoked: String? = null
            val receiver = IrohAgentMessageReceiver(
                router = IrohAgentMessageRouter("target"),
                conversationsFor = { emptyList() },
                onDeliver = { _, _ -> error("must not dispatch") },
                authenticate = { mail, peer -> mail.fromAgentId == peer && revoked != "sender_not_authenticated" },
                targetExists = { revoked != "target_not_authorized" },
                mailboxStore = store,
                onMailboxStored = { observed += it },
            )
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var checks = 0
            receiver.deliveryRefusal = {
                if (++checks == 2) {
                    entered.complete(Unit)
                    resume.await()
                }
                null
            }
            val delivery = async { receiver.respond(message(), "sender") }
            withTimeout(5.seconds) { entered.await() }
            revoked = reason
            resume.complete(Unit)
            assertEquals(DeliveryOutcome(false, reason), delivery.await())
            assertTrue(store.messages.isEmpty())
            assertTrue(observed.isEmpty())

            revoked = null
            assertEquals(DeliveryOutcome(true, "mailbox_stored"), receiver.respond(message(), "sender"))
            assertEquals(1, store.messages.size)
            assertEquals(store.messages, observed)
        }
    }

    @Test
    fun cancellationOrFailureDuringReservedAdmissionAllowsRetry() = runBlocking {
        val store = RecordingMailboxStore()
        val receiver = store.receiver()
        val entered = CompletableDeferred<Unit>()
        var reads = 0
        receiver.deliveryRefusal = {
            if (++reads == 2) {
                entered.complete(Unit)
                awaitCancellation()
            }
            null
        }
        val pending = async { receiver.respond(message(), "sender") }
        withTimeout(5.seconds) { entered.await() }
        pending.cancelAndJoin()
        assertTrue(store.messages.isEmpty())

        reads = 0
        receiver.deliveryRefusal = {
            if (++reads == 2) error("admission interrupted")
            null
        }
        assertFailsWith<IllegalStateException> { receiver.respond(message(), "sender") }
        assertTrue(store.messages.isEmpty())
        receiver.deliveryRefusal = { null }
        assertEquals(DeliveryOutcome(true, "mailbox_stored"), receiver.respond(message(), "sender"))
        assertEquals(1, store.messages.size)
    }

    @Test
    fun cancellationAfterAStoreCommitsPreservesTheDurableReceipt() = runBlocking {
        val backing = RecordingMailboxStore()
        val store = object : AgentMailboxStore by backing {
            override fun store(message: MailboxInboundMessage): Boolean {
                check(backing.store(message))
                throw CancellationException("interrupted after write")
            }
        }
        val receiver = store.receiver()
        assertFailsWith<CancellationException> { receiver.respond(message(), "sender") }
        assertEquals(DeliveryOutcome(true, "duplicate_persisted"), receiver.respond(message(), "sender"))
        assertEquals(1, backing.messages.size)
    }

    @Test
    fun losingPlacementAfterStorageSuppressesOnlyTheWake() = runBlocking {
        for (reason in listOf("not_holder: agent lives on other", "placement_unavailable")) {
            val store = RecordingMailboxStore()
            val observed = mutableListOf<MailboxInboundMessage>()
            val receiver = store.receiver(onStored = { observed += it })
            receiver.deliveryRefusal = { if (store.messages.isEmpty()) null else reason }

            assertEquals(DeliveryOutcome(true, "mailbox_stored"), receiver.respond(message(), "sender"))
            assertTrue(observed.isEmpty())
            receiver.deliveryRefusal = { null }
            assertEquals(DeliveryOutcome(true, "duplicate_persisted"), receiver.respond(message(), "sender"))
            assertEquals(1, store.messages.size)
            assertTrue(observed.isEmpty())
        }
    }

    @Test
    fun cancellationDuringTheWakeCheckLeavesASettledReceipt() = runBlocking {
        val store = RecordingMailboxStore()
        val receiver = store.receiver()
        receiver.deliveryRefusal = {
            if (store.messages.isNotEmpty()) throw CancellationException("owner stopped")
            null
        }

        assertFailsWith<CancellationException> { receiver.respond(message(), "sender") }
        receiver.deliveryRefusal = { null }
        assertEquals(DeliveryOutcome(true, "duplicate_persisted"), receiver.respond(message(), "sender"))
        assertEquals(1, store.messages.size)
    }

    @Test
    fun interruptedSettlementNeedsAnExactReceiptAndNeverStoresOrWakesAgain() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory("mailbox-interrupted").toFile()
        try {
            val journal = File(directory, "receipts.json")
            val store = RecordingMailboxStore()
            val observed = mutableListOf<MailboxInboundMessage>()
            val first = store.receiver(journal, onStored = { observed += it })
            lateinit var reserved: String
            first.deliveryRefusal = {
                if (journal.exists() && store.messages.isEmpty()) reserved = journal.readText()
                null
            }
            assertEquals(DeliveryOutcome(true, "mailbox_stored"), first.respond(message(), "sender"))
            val original = store.messages.single()

            // Restore the journal from just before the mailbox write, as if settlement never ran.
            journal.writeText(reserved)
            val missing = RecordingMailboxStore()
            val suppressed = missing.receiver(journal, onStored = { observed += it })
            assertEquals(DeliveryOutcome(false, "duplicate_msg_id"), suppressed.respond(message(), "sender"))
            assertTrue(missing.messages.isEmpty())

            val restarted = store.receiver(journal, onStored = { observed += it })
            val conflict = DeliveryOutcome(false, "conflicting_replay")
            assertEquals(conflict, restarted.respond(message().copy(body = "changed"), "sender"))
            assertEquals(conflict, restarted.respond(message().copy(toAgentId = "other"), "sender"))
            val exact = DeliveryOutcome(true, "duplicate_persisted")
            assertEquals(exact, restarted.respond(message(), "sender"))
            assertEquals(exact, restarted.respond(message().copy(lane = "mailbox"), "sender"))
            assertEquals(listOf(original), store.messages)
            assertEquals(listOf(original), observed)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun storedDefaultMessageIsAcknowledgedAsPersistedAfterRestart() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory("a2a-mailbox-restart").toFile()
        try {
            val journal = File(directory, "receipts.json")
            val store = RecordingMailboxStore()
            assertEquals(DeliveryOutcome(true, "mailbox_stored"), store.receiver(journal = journal).respond(message(), "sender"))

            val restarted = store.receiver(journal = journal)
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
        val receiver = store.receiver(conversations = listOf(conversation("thread"))) { _, decision ->
            dispatched++
            assertEquals("thread", (decision as IrohAgentMessageRouter.RoutingDecision.Deliver).conversationId)
            DeliveryOutcome(false, "application_input_accepted")
        }

        receiver.deliveryRefusal = { error("retired routes must not consult placement") }
        assertEquals("direct_chat_delivery_retired", receiver.respond(message(conversationId = "thread"), "sender").reason)
        assertEquals("direct_chat_delivery_retired", receiver.respond(message().copy(lane = "inbox"), "sender").reason)
        assertEquals(0, dispatched)
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun missingExplicitTargetDoesNotStoreOrDispatch() = runBlocking {
        val store = RecordingMailboxStore()
        val receiver = store.receiver()

        assertEquals("direct_chat_delivery_retired", receiver.respond(message(conversationId = "missing"), "sender").reason)
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun failedMailboxStorageReleasesReservationForRetryButRejectsPersistedReplay() = runBlocking {
        val store = FlakyMailboxStore()
        val receiver = store.receiver()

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

    private class FlakyMailboxStore : AgentMailboxStore {
        var attempts = 0

        override fun recipientOf(msgId: MailboxMessageId, fromAgentId: MailboxParticipant): String? =
            saved?.takeIf { it.msgId == msgId.value && it.fromAgentId == fromAgentId.value }?.toAgentId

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

private fun AgentMailboxStore.receiver(
    journal: File? = null,
    conversations: List<IrohAgentMessageRouter.ConversationState> = emptyList(),
    onStored: (MailboxInboundMessage) -> Unit = {},
    onDeliver: suspend (IrohAgentMessage, IrohAgentMessageRouter.RoutingDecision) -> DeliveryOutcome = { _, _ ->
        DeliveryOutcome(false, "application_input_accepted")
    },
) = IrohAgentMessageReceiver(
    router = IrohAgentMessageRouter("target"),
    conversationsFor = { conversations },
    onDeliver = onDeliver,
    authenticate = { message, peer -> message.fromAgentId == peer },
    mailboxStore = this,
    journalFile = journal,
    onMailboxStored = onStored,
)

private fun message(conversationId: String? = null) =
    IrohAgentMessage("sender", "target", "body", "m", 1, conversationId = conversationId)

private fun conversation(id: String) = IrohAgentMessageRouter.ConversationState(
    ca.oculair.baken.data.model.Conversation(
        ca.oculair.baken.data.model.ConversationId(id),
        AgentId("target"),
    ),
    busy = false,
)
