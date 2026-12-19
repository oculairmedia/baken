package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.messaging.IrohAgentMessageRouter
import ca.oculair.baken.data.mailbox.AgentMailboxStore
import ca.oculair.baken.data.mailbox.MailboxInboundMessage
import ca.oculair.baken.data.mailbox.MailboxMessageId
import ca.oculair.baken.data.mailbox.MailboxParticipant
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.AgentIdNamespace
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.util.Telemetry
import computer.iroh.Connection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import java.io.File
import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.encodeToString
import kotlin.time.Duration.Companion.milliseconds

/**
 * The receive side of direct agent-to-agent messaging.
 *
 * Serves the a2a ALPN as a protocol of the host's own endpoint: read the [IrohAgentMessage]
 * envelope from an accepted connection, apply the [IrohAgentMessageRouter] policy, hand the
 * delivery decision to [onDeliver] (which lands the message in the chosen
 * conversation and triggers a turn), then ack the outcome. A dropped/duplicate/ping-pong
 * message is still acked without a repeat dispatch. A persisted duplicate is acknowledged as
 * already delivered. NO HTTP fallback.
 *
 * this used to run its own accept loop on a SECOND endpoint bound with
 * the host's secret key. Both endpoints registered the same node id with the relay, which keeps
 * only the newest, so relay-routed App Server dials (every browser client) reached the a2a-only
 * twin and failed TLS with `no_application_protocol`. As an [IrohNodeProtocolHandler] the
 * protocol rides the one host endpoint instead, demultiplexed by ALPN.
 *
 * [conversationsFor] is injected so the routing decision is testable without live state;
 * [onDeliver] performs the actual conversation land + turn. [authenticate] decides whether the
 * dialing node may speak for the message's claimed sender (production: [isFromIdentityIn]); a
 * message it refuses is acked as not delivered and never reaches routing.
 */
data class DeliveryOutcome(
    val delivered: Boolean,
    val reason: String? = null,
)

class IrohAgentMessageReceiver(
    private val router: IrohAgentMessageRouter,
    private val conversationsFor: suspend (agentId: String) -> List<IrohAgentMessageRouter.ConversationState>,
    private val onDeliver: suspend (
        message: IrohAgentMessage,
        decision: IrohAgentMessageRouter.RoutingDecision,
    ) -> DeliveryOutcome,
    private val authenticate: (message: IrohAgentMessage, peer: String) -> Boolean,
    private val journalFile: File? = null,
    /** Confirms recipient authority before an authenticated default route may persist mail. */
    private val targetExists: (message: IrohAgentMessage) -> Boolean = { true },
    private val mailboxStore: AgentMailboxStore? = null,
    /** Best-effort observer invoked only after a new durable mailbox acceptance. */
    private val onMailboxStored: (MailboxInboundMessage) -> Unit = {},
) : IrohNodeProtocolHandler {
    override val alpn: ByteArray get() = IrohAgentMessage.ALPN

    /**
     * Any peer may dial: a sender is an agent's own identity, never a paired device. Each message
     * is then authenticated against its claimed sender ([authenticate]), and the target agent is
     * gated at routing time (an unknown agent resolves no conversation).
     */
    override fun authorize(remoteEndpointId: TransportPeerId): Boolean = true

    /** Placement-enabled hosts refuse new deliveries and wakes outside the recipient's active epoch. */
    internal var deliveryRefusal: (suspend (AgentId) -> String?)? = null

    internal var journalDirectorySyncSupported: Boolean = AtomicJsonFile.directorySyncSupported
    internal var journalDirectorySync: (java.nio.file.Path) -> Unit = AtomicJsonFile::syncDirectory

    private var journalUnavailable = false
    private val routingMutex = Mutex()

    private val failures = IrohFailureLog("A2aHost", "a2a.recv_failed")

    override suspend fun accept(connection: Connection, remoteEndpointId: TransportPeerId) {
        val peer = remoteEndpointId.value
        runCatching { connection.use { receive(it, peer) } }.onFailure { e ->
            if (e is CancellationException) throw e
            failures.record(e, origin = IncomingRemote("connected", IrohFailureLog.remotePrefix(peer)))
        }
    }

    private suspend fun receive(connection: Connection, peer: String) {
        connection.acceptBi().use { stream ->
            val wire = IrohFrameCodec.readOne(stream.recv()) ?: return
            val message = IrohAgentMessage.decode(wire)
            // letta-mobile-5nspp: emit a2a.recv BEFORE ack so the recv-side
            // sensor sees the inbound even if the downstream routing/deliver
            // path drops or rewrites it. The recv and route telemetry must
            // pair 1:1 (one route per recv; a route without a recv is a bug).
            Telemetry.event(
                "A2aHost",
                "a2a.recv",
                "fromAgentId" attr message.fromAgentId,
                "toAgentId" attr message.toAgentId,
                "msgId" attr message.msgId,
                "lane" attr (message.lane ?: "mailbox"),
                "correlation" attr (message.correlation?.toString() ?: ""),
            )
            Telemetry.event("A2aHost", "a2a.transport_accepted", "msgId" attr message.msgId)
            // Route + reserve before application dispatch. The ack reports the
            // observed milestone; input acceptance alone never means persisted delivery.
            val outcome = respond(message, peer)
            val applicationAck = stream.send()
            IrohFrameCodec.write(
                applicationAck,
                IrohAgentMessageAck(
                    msgId = message.msgId,
                    accepted = true,
                    applicationDelivered = outcome.delivered,
                    reason = outcome.reason,
                ).encode(),
            )
            applicationAck.finish()
        }
    }

    /** The outcome for [message] from the dialing node [peer]: refused unless it is the claimed sender. */
    suspend fun respond(message: IrohAgentMessage, peer: String): DeliveryOutcome {
        val sender = TransportPeerId(peer)
        accessRefusal(message, sender)?.let { return it }
        // A placement refusal must not reserve the sender's message ID on this host.
        return when (val refusal = refusalFor(message.toAgentId)) {
            null -> deliver(message, sender)
            else -> DeliveryOutcome(false, refusal)
        }
    }

    private fun accessRefusal(message: IrohAgentMessage, peer: TransportPeerId): DeliveryOutcome? {
        if (!authenticate(message, peer.value)) {
            Telemetry.event(
                "A2aHost",
                "a2a.sender_rejected",
                "fromAgentId" attr message.fromAgentId,
                "toAgentId" attr message.toAgentId,
                "msgId" attr message.msgId,
                "peer" attr IrohFailureLog.remotePrefix(peer.value),
            )
            return DeliveryOutcome(false, SENDER_NOT_AUTHENTICATED)
        }
        if (mailboxStore != null && !message.usesMailboxRoute()) {
            return DeliveryOutcome(false, "direct_chat_delivery_retired")
        }
        if (message.usesMailboxRoute() && (!message.hasUnambiguousRecipient() || !targetExists(message))) {
            Telemetry.event(
                "A2aHost",
                "a2a.target_rejected",
                "fromAgentId" attr message.fromAgentId,
                "toAgentId" attr message.toAgentId,
                "msgId" attr message.msgId,
            )
            return DeliveryOutcome(false, TARGET_NOT_AUTHORIZED)
        }
        return null
    }

    private suspend fun notifyStored(inbound: MailboxInboundMessage) {
        runCatching {
            if (refusalFor(inbound.toAgentId) == null) {
                currentCoroutineContext().ensureActive()
                onMailboxStored(inbound)
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            failures.record(error, origin = IncomingRemote("mailbox_observer", "local"))
        }
    }

    private suspend fun deliver(message: IrohAgentMessage, peer: TransportPeerId): DeliveryOutcome {
        val candidates = if (message.usesMailboxRoute()) emptyList() else conversationsFor(message.toAgentId)
        currentCoroutineContext().ensureActive()
        val decision = runCatching {
            // Do not lose a committed reservation to cancellation while returning from journal IO.
            withContext(NonCancellable) {
                updateRouting {
                    router.route(message.fromAgentId, message.msgId, candidates,
                        IrohAgentMessageRouter.InboundAddress(message.conversationId, message.lane))
                }
            }
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            failures.record(error, origin = IncomingRemote("journal", "local"))
            return DeliveryOutcome(false, "reservation_journal_failure")
        }
        if (decision !is IrohAgentMessageRouter.RoutingDecision.Dropped) {
            return deliverReserved(message, peer, decision)
        }
        currentCoroutineContext().ensureActive()
        val persisted = decision.reason == "duplicate_persisted"
        // A crash can leave a committed mailbox entry behind an unfinished reservation.
        // Require an exact receipt and never dispatch, release the reservation or wake on replay.
        return if (message.usesMailboxRoute() && (persisted || decision.reason == "duplicate_msg_id")) {
            checkDelivery(message, peer, message.inbound())
                ?: DeliveryOutcome(false, if (persisted) "conflicting_replay" else decision.reason)
        } else {
            DeliveryOutcome(persisted, decision.reason)
        }
    }

    /** The journal, receipt lookup and placement can all outlive a sender binding or recipient. */
    private suspend fun checkDelivery(
        message: IrohAgentMessage,
        peer: TransportPeerId,
        inbound: MailboxInboundMessage?,
    ): DeliveryOutcome? {
        currentCoroutineContext().ensureActive()
        val prior = inbound?.let { mailboxStore?.priorReceipt(it) }
        val refusal = refusalFor(message.toAgentId)
        currentCoroutineContext().ensureActive()
        if (inbound != null) accessRefusal(message, peer)?.let { return it }
        return if (refusal != null) DeliveryOutcome(false, refusal) else prior
    }

    private suspend fun deliverReserved(
        message: IrohAgentMessage,
        peer: TransportPeerId,
        decision: IrohAgentMessageRouter.RoutingDecision,
    ): DeliveryOutcome {
        val inbound = if (decision is IrohAgentMessageRouter.RoutingDecision.MailboxStore) message.inbound() else null
        var attempted = false
        val outcome = runCatching {
            checkDelivery(message, peer, inbound)?.let { return@runCatching it }
            attempted = true
            when {
                inbound == null -> dispatchWithTimeout { onDeliver(message, decision) }
                mailboxStore?.store(inbound) == true -> DeliveryOutcome(true, "mailbox_stored")
                else -> DeliveryOutcome(false, "mailbox_store_failure")
            }
        }.getOrElse { failure ->
            settle(message, if (attempted) mailboxStore.interruptedState(inbound) else null)
            throw failure
        }
        val committed = settle(message, outcome.reservationState(attempted))
        currentCoroutineContext().ensureActive()
        if (!committed) return DeliveryOutcome(false, "reservation_journal_failure")
        if (attempted && outcome.delivered) inbound?.let { notifyStored(it) }
        return outcome
    }

    private suspend fun settle(message: IrohAgentMessage, state: IrohAgentMessageRouter.ReservationState?): Boolean =
        withContext(NonCancellable) {
            runCatching {
                updateRouting {
                    router.settle(AgentId(message.fromAgentId), MessageId(message.msgId), state)
                }
                true
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                // The durable RESERVED entry is still suppressive; never claim a released rejection.
                failures.record(error, origin = IncomingRemote("journal", "local"))
                false
            }
        }

    /** Marks authoritative transcript evidence without permitting another application dispatch. */
    suspend fun markPersisted(sender: AgentId, msgId: MessageId) {
        updateRouting { router.settle(sender, msgId, IrohAgentMessageRouter.ReservationState.PERSISTED) }
    }

    private suspend fun <T> updateRouting(block: () -> T): T = routingMutex.withLock {
        withContext(Dispatchers.IO) {
            val file = journalFile ?: return@withContext block()
            AtomicJsonFile.withProcessLock(file.toPath()) {
                check(!journalUnavailable && !pendingJournal(file).exists()) {
                    "A2A receipt journal needs reconciliation"
                }
                val previous = if (file.exists()) {
                    require(file.length() in 1..MAX_JOURNAL_BYTES) { "A2A receipt journal exceeds its bound" }
                    file.readText().also {
                        router.restore(LettaJson.persisted.decodeFromString<IrohAgentMessageRouter.Snapshot>(it))
                    }
                } else null
                val result = block()
                val encoded = LettaJson.persisted.encodeToString(router.snapshot())
                require(encoded.toByteArray().size <= MAX_JOURNAL_BYTES)
                writeJournalOrRestore(file, encoded to previous)
                result
            }
        }
    }

    /** A durable barrier exists before replacement, so failed rollback cannot disappear on restart. */
    private fun writeJournalOrRestore(file: File, snapshots: Pair<String, String?>) {
        val (next, previous) = snapshots
        val pending = pendingJournal(file)
        writeJournal(pending, "A2A receipt journal needs reconciliation")
        runCatching {
            writeJournal(file, next)
            java.nio.file.Files.delete(pending.toPath())
        }.getOrElse { failure ->
            // Only remove the barrier after a fully synced rollback. A failed restore leaves it
            // durable, and every receiver checks it under the same process lock before admission.
            runCatching {
                checkNotNull(previous)
                writeJournal(file, previous)
                java.nio.file.Files.delete(pending.toPath())
            }.onFailure { restoreFailure ->
                journalUnavailable = true
                failure.addSuppressed(restoreFailure)
            }
            throw failure
        }
        // Barrier cleanup need not be durable: resurrection after a crash only denies admission.
    }

    private fun writeJournal(file: File, encoded: String) =
        AtomicJsonFile.write(file.toPath().toAbsolutePath(), encoded, requireAtomic = true,
            directorySyncSupported = journalDirectorySyncSupported, syncDirectory = journalDirectorySync)

    private companion object {
        const val MAX_JOURNAL_BYTES = 4L * 1024 * 1024
        const val SENDER_NOT_AUTHENTICATED = "sender_not_authenticated"
        const val TARGET_NOT_AUTHORIZED = "target_not_authorized"
    }
}

private const val DELIVERY_TIMEOUT_MS = 10_000L

private suspend fun dispatchWithTimeout(deliver: suspend () -> DeliveryOutcome): DeliveryOutcome = runCatching {
    withTimeout(DELIVERY_TIMEOUT_MS.milliseconds) { deliver() }
}.getOrElse { error ->
    if (error is CancellationException && error !is TimeoutCancellationException) throw error
    DeliveryOutcome(false, "delivery_timeout")
}

private val DEFINITE_FAILURES = setOf(
    "application_enqueue_failure",
    "conversation_create_failure",
    "application_input_rejected",
)

private fun DeliveryOutcome.reservationState(attempted: Boolean): IrohAgentMessageRouter.ReservationState? = when {
    delivered -> IrohAgentMessageRouter.ReservationState.PERSISTED
    !attempted -> null
    reason == "application_input_accepted" -> IrohAgentMessageRouter.ReservationState.ACCEPTED
    reason in DEFINITE_FAILURES || reason == "mailbox_store_failure" -> null
    else -> IrohAgentMessageRouter.ReservationState.AMBIGUOUS
}

private suspend fun IrohAgentMessageReceiver.refusalFor(recipient: String): String? =
    deliveryRefusal?.invoke(AgentId(AgentIdNamespace.normalizeToBareId(recipient)))

private fun pendingJournal(file: File): File = File("${file.absolutePath}.pending")

/** An interrupted store may have committed. Keep unknown results and interrupted chat dispatches suppressive. */
private fun AgentMailboxStore?.interruptedState(inbound: MailboxInboundMessage?): IrohAgentMessageRouter.ReservationState? =
    when (inbound?.let { runCatching { this?.matchesStored(it) }.getOrNull() }) {
        true -> IrohAgentMessageRouter.ReservationState.PERSISTED
        false -> null
        null -> IrohAgentMessageRouter.ReservationState.AMBIGUOUS
    }

private fun IrohAgentMessage.usesMailboxRoute(): Boolean = conversationId == null && (lane == null || lane == "mailbox")

// A second prefix would make the placement and wake boundaries disagree on the recipient.
private fun IrohAgentMessage.hasUnambiguousRecipient(): Boolean {
    val recipient = AgentIdNamespace.normalizeToBareId(toAgentId)
    return recipient.isNotBlank() && AgentIdNamespace.normalizeToBareId(recipient) == recipient
}

private fun IrohAgentMessage.inbound() = MailboxInboundMessage(
    msgId, fromAgentId, AgentIdNamespace.normalizeToBareId(toAgentId), body, ts, replyTo, threadId,
)

/** Receipts can outlive the journal. Verify the exact stored key, including legacy prefixed recipients. */
private fun AgentMailboxStore.priorReceipt(inbound: MailboxInboundMessage): DeliveryOutcome? {
    val id = MailboxMessageId(inbound.msgId)
    val recipient = recipientOf(id, MailboxParticipant(inbound.fromAgentId))
    if (recipient == null) {
        // The routing journal groups both spellings of a sender. Its expiry cannot make that key fresh.
        val bare = AgentIdNamespace.normalizeToBareId(inbound.fromAgentId)
        val alternate = if (bare == inbound.fromAgentId) AgentIdNamespace.toMatrixId(bare) else bare
        if (recipientOf(id, MailboxParticipant(alternate)) == null) return null
        return DeliveryOutcome(false, "conflicting_replay")
    }
    val matched = AgentIdNamespace.normalizeToBareId(recipient) == inbound.toAgentId &&
        matchesStored(inbound.copy(toAgentId = recipient))
    return DeliveryOutcome(matched, if (matched) "duplicate_persisted" else "conflicting_replay")
}
