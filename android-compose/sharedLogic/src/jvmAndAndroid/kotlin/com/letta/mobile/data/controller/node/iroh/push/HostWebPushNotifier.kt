package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.PairedPeer
import com.letta.mobile.data.controller.node.iroh.feed.JournalKey
import com.letta.mobile.data.controller.node.iroh.feed.mayReadFeed
import com.letta.mobile.data.controller.node.iroh.feed.reply.SettledJournalReply
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.runtime.PendingApprovalDetails
import com.letta.mobile.data.runtime.TurnRuntimeKey
import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class PushPeerDirectory(
    val current: (TransportPeerId) -> PairedPeer?,
    val list: () -> List<PairedPeer>,
)

internal fun interface PushActiveViewer {
    suspend fun isViewing(peerEndpointId: TransportPeerId, conversationId: ConversationId): Boolean
}

/** Deliveries are queued on the node's lifetime, with a separate bounded queue for each paired device. */
internal class HostWebPushNotifier(
    private val host: WebPushHost,
    private val peers: PushPeerDirectory,
    private val viewing: PushActiveViewer,
    private val approvals: StateFlow<Map<TurnRuntimeKey, List<PendingApprovalDetails>>>,
    private val agentName: suspend (AgentId) -> String?,
) {
    private val incoming = Channel<WebPushNotification>(PENDING_NOTIFICATIONS)
    private val pairingChanged = Channel<Unit>(Channel.CONFLATED)

    fun start(scope: CoroutineScope, dispatcher: CoroutineDispatcher = Dispatchers.IO): Job {
        val coordinator = scope.launch(dispatcher) {
            val outboxes = mutableMapOf<String, DeviceOutbox>()
            launch { collectApprovals() }
            launch {
                while (true) {
                    delay(1.minutes)
                    reconcilePairing()
                }
            }
            reconcile(outboxes)
            while (true) {
                select<Unit> {
                    pairingChanged.onReceive { reconcile(outboxes) }
                    incoming.onReceive { notification -> fanOut(notification, outboxes) }
                }
            }
        }
        coordinator.invokeOnCompletion {
            incoming.cancel()
            pairingChanged.cancel()
        }
        return coordinator
    }

    fun onSettledReply(key: JournalKey, reply: SettledJournalReply) {
        offer(WebPushNotification.reply(key, reply))
    }

    fun reconcilePairing() {
        pairingChanged.trySend(Unit)
    }

    private fun offer(notification: WebPushNotification): Boolean =
        incoming.trySend(notification).isSuccess.also { queued ->
            if (!queued) Telemetry.event(TAG, "event.queue_unavailable")
        }

    private suspend fun collectApprovals() {
        val seen = linkedSetOf<PushApprovalToken>()
        approvals.collect { snapshot ->
            seen.removeAll { !it.isParked(snapshot) }
            for ((runtime, details) in snapshot) {
                if (!details.all { offerNewApproval(runtime, it, seen) }) break
            }
        }
    }

    private fun offerNewApproval(
        runtime: TurnRuntimeKey,
        detail: PendingApprovalDetails,
        seen: MutableSet<PushApprovalToken>,
    ): Boolean {
        if (seen.size == MAX_TRACKED_APPROVALS) return false
        val token = PushApprovalToken(runtime, detail.approvalId)
        if (token in seen) return true
        val notification = WebPushNotification.approval(runtime, detail) ?: return true
        return offer(notification).also { queued -> if (queued) seen += token }
    }

    private suspend fun CoroutineScope.fanOut(
        notification: WebPushNotification,
        outboxes: MutableMap<String, DeviceOutbox>,
    ) = isolate("fanout") {
        val subscriptions = reconcile(outboxes)
        if (subscriptions.isEmpty()) return@isolate
        val card = notification.card
        val name = withTimeoutOrNull(1.seconds) { isolate("agent_name") { agentName(AgentId(card.agentId)) } }
        val payload = card.withAgentName(name).encodeBounded() ?: run {
            Telemetry.event(TAG, "event.payload_too_large")
            return@isolate
        }
        for (subscription in subscriptions) {
            val outbox = outboxes.getOrPut(subscription.peerEndpointId) {
                val queue = Channel<PushDelivery>(PENDING_PER_DEVICE)
                DeviceOutbox(subscription.pairingGeneration, queue, launch { for (delivery in queue) deliver(delivery) })
            }
            if (!outbox.queue.trySend(PushDelivery(subscription, notification, payload)).isSuccess) {
                Telemetry.event(TAG, "device.queue_full")
            }
        }
    }

    private fun reconcile(outboxes: MutableMap<String, DeviceOutbox>): List<WebPushSubscription> =
        isolate("reconcile") {
            val currentPairing = peers.list().associate { it.nodeId to it.pairedAtMs }
            val subscriptions = host.subscriptions.list().take(MAX_DEVICES).filter { subscription ->
                if (currentPairing[subscription.peerEndpointId] == subscription.pairingGeneration) {
                    true
                } else {
                    isolate("prune") { host.subscriptions.deleteIfCurrent(subscription) }
                    false
                }
            }
            val active = subscriptions.associate { it.peerEndpointId to it.pairingGeneration }
            val retired = outboxes.filter { (peerId, outbox) -> active[peerId] != outbox.pairingGeneration }
            retired.forEach { (peerId, outbox) ->
                outboxes.remove(peerId)
                outbox.queue.cancel()
                outbox.worker.cancel()
            }
            subscriptions
        }.orEmpty()

    private suspend fun deliver(delivery: PushDelivery) {
        isolate("send") {
            val (subscription, notification, payload) = delivery
            val peerId = TransportPeerId(subscription.peerEndpointId)
            if (viewing.isViewing(peerId, ConversationId(notification.card.conversationId))) return@isolate
            if (!mayDeliver(delivery)) return@isolate
            val result = withTimeoutOrNull(10.seconds) {
                val options = WebPushDeliveryOptions(notification.ttlSeconds, notification.topic, WebPushUrgency.High)
                host.sender.send(subscription, payload, options)
            }
            when (result) {
                WebPushSendResult.Delivered -> Telemetry.event(TAG, "subscription.delivered")
                WebPushSendResult.SubscriptionExpired -> {
                    host.subscriptions.deleteIfCurrent(subscription)
                    Telemetry.event(TAG, "subscription.expired")
                }
                is WebPushSendResult.TransientFailure -> Telemetry.event(TAG, "subscription.failed")
                null -> Telemetry.event(TAG, "subscription.timed_out")
            }
        }
    }

    private fun mayDeliver(delivery: PushDelivery): Boolean {
        val (subscription, notification) = delivery
        if (notification.approval?.isParked(approvals.value) == false) return false
        if (host.subscriptions.get(subscription.peerEndpointId) != subscription) return false
        val peer = peers.current(TransportPeerId(subscription.peerEndpointId))
        if (peer == null || peer.pairedAtMs != subscription.pairingGeneration) {
            host.subscriptions.deleteIfCurrent(subscription)
            return false
        }
        return peer.mayReceive(notification)
    }

    private fun PairedPeer.mayReceive(notification: WebPushNotification): Boolean {
        if (!IrohPeerCapabilities.isAllowed(capabilities, IrohPeerCapabilities.CHAT_READ)) return false
        // No persisted conversation grants exist yet. Without a live view, only roles with durable global
        // conversation-read access have scope; an agent restriction still applies to every event.
        val context = AdminRpcRequestContext(
            authenticated = true,
            authorizedConversationIds = IrohPeerCapabilities.conversationScope(capabilities, viewedConversationId = null),
            authorizedAgentIds = agentIds,
        )
        return mayReadFeed(notification.card.conversationId, AgentId(notification.card.agentId), context)
    }

    private fun PushApprovalToken.isParked(snapshot: Map<TurnRuntimeKey, List<PendingApprovalDetails>>): Boolean =
        snapshot[runtime].orEmpty().any { it.approvalId == approvalId }

    private class DeviceOutbox(
        val pairingGeneration: Long,
        val queue: Channel<PushDelivery>,
        val worker: Job,
    )

    private data class PushDelivery(
        val subscription: WebPushSubscription,
        val notification: WebPushNotification,
        val payload: ByteArray,
    )
}

private inline fun <T> isolate(operation: String, block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    // A request exception can name the endpoint URL. Record the failing boundary only.
    Telemetry.event(TAG, "operation.failed", "operation" attr operation)
    null
}

private const val TAG = "HostWebPush"
private const val MAX_DEVICES = 64
private const val PENDING_NOTIFICATIONS = 32
private const val PENDING_PER_DEVICE = 8
private const val MAX_TRACKED_APPROVALS = 256
