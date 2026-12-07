package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.PairedPeer
import com.letta.mobile.data.controller.node.iroh.feed.JournalKey
import com.letta.mobile.data.controller.node.iroh.feed.reply.SettledJournalReply
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.model.RunId
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.runtime.PendingApprovalDetails
import com.letta.mobile.data.runtime.TurnRuntimeKey
import com.letta.mobile.data.serialization.LettaJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class HostWebPushNotifierTest {
    @Test
    fun onlyCurrentlyPairedPeersAuthorizedToReadTheOfflineConversationReceiveIt() = runTest {
        val fixture = Fixture()
        fixture.subscribe("offline")
        fixture.subscribe("viewing")
        fixture.subscribe("other-view")
        fixture.subscribe("other-agent", agentIds = setOf("agent-b"))
        fixture.subscribe("read-only", capabilities = setOf(IrohPeerCapabilities.CHAT_READ))
        fixture.subscribe("no-chat", capabilities = setOf(IrohPeerCapabilities.CONVERSATION_MANAGE))
        fixture.subscribe("revoked")
        fixture.peers.remove("revoked")
        fixture.subscribe("repaired")
        fixture.peers["repaired"] = assertNotNull(fixture.peers["repaired"]).copy(pairedAtMs = 2)
        fixture.views["viewing"] = "conv-a"
        fixture.views["other-view"] = "conv-b"
        val notifier = fixture.start(this)

        notifier.onSettledReply(KEY, REPLY)
        runCurrent()

        assertEquals(listOf("offline", "other-view"), fixture.deliveries.map { it.endpoint })
        assertEquals(
            WebPushCard.TurnReply(
                agentId = "agent-a",
                conversationId = "conv-a",
                messageId = "message-1",
                runId = "run-1",
                preview = "A reply",
            ),
            fixture.deliveries.first().card,
        )
        assertNull(fixture.store.get("revoked"))
        assertNull(fixture.store.get("repaired"))
        assertNotNull(fixture.store.get("read-only"))
    }

    @Test
    fun approvalsAreSentOnlyOnceWhileParkedAndUseAnAgentQualifiedDefault() = runTest {
        val fixture = Fixture()
        fixture.subscribe("phone")
        fixture.start(this)
        val runtime = TurnRuntimeKey("agent-a", "default")
        val first = PendingApprovalDetails("request-1", "tool-1", "Bash")
        val second = PendingApprovalDetails("request-2", "tool-2", "Read")

        fixture.approvals.value = mapOf(runtime to listOf(first))
        runCurrent()
        fixture.approvals.value = mapOf(runtime to listOf(first.copy(blockedPath = "/private"), second))
        runCurrent()
        fixture.approvals.value = emptyMap()
        runCurrent()

        val cards = fixture.deliveries.map { it.card as WebPushCard.ApprovalNeeded }
        assertEquals(listOf("request-1", "request-2"), cards.map { it.requestId })
        assertEquals(listOf("conv-default-agent-a", "conv-default-agent-a"), cards.map { it.conversationId })
        assertEquals(listOf("Bash", "Read"), cards.map { it.toolName })
        val topic = assertNotNull(fixture.deliveries.first().topic)
        assertEquals(topic, fixture.deliveries.last().topic)
        assertTrue(topic.matches(Regex("[A-Za-z0-9_-]{1,32}")))
        assertTrue(fixture.deliveries.all { it.ttlSeconds == 3_600 })
    }

    @Test
    fun oversizedOptionalTextDoesNotDropRepliesOrApprovals() = runTest {
        val fixture = Fixture()
        fixture.subscribe("phone")
        val notifier = fixture.start(this)
        val preview = ("😀" + '\u0001'.toString().repeat(12)).repeat(32)
        val approval = PendingApprovalDetails("request-1", "tool-1", "\"".repeat(800))
        notifier.onSettledReply(KEY, SettledJournalReply(MessageId("message-1"), RunId("run-1"), preview))
        fixture.approvals.value = mapOf(TurnRuntimeKey("agent-a", "conv-a") to listOf(approval))
        runCurrent()

        val cards = fixture.deliveries.map { it.card }
        val reply = cards.filterIsInstance<WebPushCard.TurnReply>().single()
        assertEquals("message-1", reply.messageId)
        assertEquals("run-1", reply.runId)
        assertEquals("conv-a", reply.conversationId)
        assertTrue(reply.preview.endsWith("…") && preview.startsWith(reply.preview.dropLast(1)))
        assertFalse(reply.preview.dropLast(1).last().isHighSurrogate())
        val card = cards.filterIsInstance<WebPushCard.ApprovalNeeded>().single()
        assertEquals("request-1", card.requestId)
        assertEquals("agent-a", card.agentId)
        assertNull(card.toolName)
        assertTrue(cards.all { LettaJson.wire.encodeToString(it).encodeToByteArray().size <= 1_500 })
    }

    @Test
    fun aCardWithAnOversizedIdentifierIsDroppedWithoutRewritingIt() = runTest {
        val fixture = Fixture()
        fixture.subscribe("phone")
        val notifier = fixture.start(this)

        notifier.onSettledReply(KEY, SettledJournalReply(MessageId("m".repeat(1_500)), RunId("run-1"), "A reply"))
        runCurrent()

        assertTrue(fixture.deliveries.isEmpty())
    }

    @Test
    fun aSlowDeviceDoesNotBlockOtherEventsAndRevocationCancelsItsSend() = runTest {
        val cancelled = CompletableDeferred<Unit>()
        val fixture = Fixture { subscription ->
            when (subscription.peerEndpointId) {
                "throws" -> error("provider exception")
                "slow" -> try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
                else -> WebPushSendResult.Delivered
            }
        }
        fixture.subscribe("slow")
        fixture.subscribe("throws")
        fixture.subscribe("healthy")
        val notifier = fixture.start(this)
        repeat(2) {
            notifier.onSettledReply(KEY, REPLY)
            runCurrent()
        }

        assertEquals(2, fixture.deliveries.count { it.endpoint == "healthy" })
        assertEquals(1, fixture.deliveries.count { it.endpoint == "slow" })
        assertFalse(cancelled.isCompleted)
        fixture.peers.remove("slow")
        notifier.reconcilePairing()
        runCurrent()

        assertTrue(cancelled.isCompleted)
        assertNull(fixture.store.get("slow"))
    }

    @Test
    fun expirationCannotDeleteAReplacementButDeletesTheSameRegistration() = runTest {
        val respond = CompletableDeferred<Unit>()
        val fixture = Fixture {
            respond.await()
            WebPushSendResult.SubscriptionExpired
        }
        val original = fixture.subscribe("rotates")
        fixture.subscribe("expired")
        val notifier = fixture.start(this)
        notifier.onSettledReply(KEY, REPLY)
        runCurrent()

        val replacement = original.copy(registrationId = "new-id")
        fixture.store.upsert(replacement)
        respond.complete(Unit)
        runCurrent()

        assertEquals(replacement, fixture.store.get("rotates"))
        assertNull(fixture.store.get("expired"))
    }

    @Test
    fun eachHostUsesItsOwnNameForBothCardTypes() = runTest {
        val hosts = listOf("Ada", "Babbage").map { name ->
            Fixture().apply {
                subscribe("phone")
                agentName = { id -> name.takeIf { id == KEY.agentId } }
            }
        }
        for (host in hosts) {
            host.start(this).onSettledReply(KEY, REPLY)
            host.approvals.value = mapOf(
                TurnRuntimeKey("agent-a", "conv-a") to listOf(PendingApprovalDetails("request-1", "tool-1", "Bash")),
            )
        }
        runCurrent()

        for ((host, name) in hosts.zip(listOf("Ada", "Babbage"))) {
            val reply = host.deliveries.map { it.card }.filterIsInstance<WebPushCard.TurnReply>().single()
            assertEquals(name, reply.agentName)
            val approval = host.deliveries.map { it.card }.filterIsInstance<WebPushCard.ApprovalNeeded>().single()
            assertEquals(name, approval.agentName)
        }
    }

    @Test
    fun missingAndFailedNamesKeepSendingCards() = runTest {
        val host = Fixture().apply { subscribe("phone") }
        val notifier = host.start(this)
        notifier.onSettledReply(KEY, REPLY)
        runCurrent()

        host.agentName = { error("Backend unavailable") }
        host.approvals.value = mapOf(
            TurnRuntimeKey("agent-a", "conv-a") to listOf(PendingApprovalDetails("request-1", "tool-1", "Bash")),
        )
        runCurrent()

        assertEquals(listOf(null, null), host.deliveries.map { it.card.agentName })
    }

    private class Fixture(result: suspend (WebPushSubscription) -> WebPushSendResult = { WebPushSendResult.Delivered }) {
        val peers = mutableMapOf<String, PairedPeer>()
        val views = mutableMapOf<String, String>()
        val store = TestPushSubscriptionStore()
        val approvals = MutableStateFlow<Map<TurnRuntimeKey, List<PendingApprovalDetails>>>(emptyMap())
        val deliveries = mutableListOf<RecordedDelivery>()
        var agentName: suspend (AgentId) -> String? = { null }
        private val host = WebPushHost(
            routes = { },
            subscriptions = store,
            sender = WebPushSender { subscription, payload, options ->
                val card = LettaJson.wire.decodeFromString<WebPushCard>(payload.decodeToString())
                deliveries += RecordedDelivery(subscription.peerEndpointId, card, options.ttlSeconds, options.topic)
                result(subscription)
            },
        )

        fun start(scope: TestScope) = HostWebPushNotifier(
            host,
            PushPeerDirectory({ peers[it.value] }) { peers.values.toList() },
            PushActiveViewer { peer, conversation -> views[peer.value] == conversation.value },
            approvals,
            { agentName(it) },
        ).also { it.start(scope.backgroundScope, StandardTestDispatcher(scope.testScheduler)) }

        fun subscribe(
            endpoint: String,
            capabilities: Set<String> = IrohPeerCapabilities.CHAT_ROLE,
            agentIds: Set<String>? = null,
        ): WebPushSubscription {
            peers[endpoint] = PairedPeer(endpoint, "Phone", 1, capabilities, agentIds)
            return WebPushSubscription(
                peerEndpointId = endpoint,
                endpointUrl = "https://push.example.invalid/",
                p256dh = "fixture",
                auth = "fixture",
                updatedAtMs = 1,
                pairingGeneration = 1,
                registrationId = "first",
            ).also(store::upsert)
        }
    }

    private data class RecordedDelivery(
        val endpoint: String,
        val card: WebPushCard,
        val ttlSeconds: Int,
        val topic: String?,
    )

    private companion object {
        val KEY = JournalKey(AgentId("agent-a"), ConversationId("conv-a"))
        val REPLY = SettledJournalReply(MessageId("message-1"), RunId("run-1"), "A reply")
    }
}

private class TestPushSubscriptionStore : PushSubscriptionStore {
    private val subscriptions = linkedMapOf<String, WebPushSubscription>()

    override fun get(peerEndpointId: String) = subscriptions[peerEndpointId]
    override fun list() = subscriptions.values.toList()

    override fun upsert(subscription: WebPushSubscription) {
        subscriptions[subscription.peerEndpointId] = subscription
    }

    override fun delete(peerEndpointId: String) = subscriptions.remove(peerEndpointId) != null

    override fun deleteIfCurrent(subscription: WebPushSubscription) =
        subscriptions.remove(subscription.peerEndpointId, subscription)
}
