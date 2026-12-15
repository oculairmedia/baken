package com.letta.mobile.data.node

import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.HostId
import com.letta.mobile.data.node.attach.NodeSessionDialer
import com.letta.mobile.data.node.carrier.InProcessNodeCarrier
import com.letta.mobile.data.node.carrier.NodeAddress
import com.letta.mobile.data.node.carrier.NodeCarrier
import com.letta.mobile.data.node.carrier.NodeFrame
import com.letta.mobile.data.node.carrier.NodeLink
import com.letta.mobile.data.node.carrier.NodeLinkClosure
import com.letta.mobile.data.node.carrier.NodePeerAcceptor
import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.node.carrier.NodePeerLink
import com.letta.mobile.data.pairing.PairedHost
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.iroh.IrohConnectConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class PairedSiblingSessionTest {
    private val source = HostId("a1".repeat(32))
    private val target = HostId("b2".repeat(32))
    private val hosts = listOf(source, target).map { PairedHost(it.value, "${it.value}@127.0.0.1:7777") }
    private val agent = AgentId("agent-1")
    private val conversation = ConversationId("conv-1")

    private fun choice() = checkNotNull(PairedSiblingSelection.select(hosts, source, target, agent, conversation))

    private val params = buildJsonObject {
        put("agent_id", agent.value)
        put("conversation_id", conversation.value)
    }

    @Test
    fun selectionRequiresTwoDistinctUnambiguousPairedEndpoints() {
        fun select(rows: List<PairedHost>, destination: HostId = target) =
            PairedSiblingSelection.select(rows, source, destination, agent, conversation)
        assertNull(select(hosts, source))
        assertNull(select(hosts.drop(1)))
        assertNull(select(hosts.take(1)))
        assertNull(select(hosts + hosts.last()))
        assertNull(select(listOf(hosts.first(), hosts.last().copy(dialAddress = source.value))))
        assertNull(PairedSiblingSelection.select(hosts, source, target, agent, ConversationId("conv-default-agent-2")))
        assertNotNull(select(hosts))
    }

    @Test
    fun aSingleCredentialFreeDialOnlyReadsThisPlacementAndConversation() = runTest {
        val node = SiblingNode(backgroundScope, target)
        val selected = MutableStateFlow<PairedSiblingSelection?>(choice())
        val escaped = checkNotNull(selected.value).attach(selected, { true }, { node }, { it == node.placement }) { lease ->
            assertEquals(target, lease.endpoint)
            assertTrue(lease.isCurrent())
            assertFalse(lease.call("node.agent.move", params).success)
            assertFalse(lease.call("feed.subscribe", JsonObject(params + ("agent_id" to JsonPrimitive("other")))).success)
            assertFalse(lease.call("feed.subscribe", JsonObject(params + ("conversation_id" to JsonPrimitive("other")))).success)
            assertFalse(lease.call("feed.subscribe", JsonObject(params + ("from" to JsonPrimitive("bad")))).success)
            val push = async(start = CoroutineStart.UNDISPATCHED) { lease.pushes.first() }
            assertTrue(lease.call("feed.subscribe", params).success)
            node.push("other", conversation.value)
            node.push(agent.value, "other")
            node.push(agent.value, conversation.value)
            assertEquals(JsonPrimitive(agent.value), push.await()["agent_id"])
            assertEquals(JsonPrimitive(conversation.value), push.await()["conversation"])
            lease
        }
        val retired = assertNotNull(escaped)
        assertFalse(retired.isCurrent())
        assertFalse(retired.call("feed.subscribe", params).success)
        assertNull(retired.connection.value)
        assertEquals(1, node.dials)
        assertEquals(hosts.last().dialAddress, node.requested)
        assertFalse("token" in assertNotNull(node.auth).json)
        assertEquals(JsonArray(listOf(JsonPrimitive("frame_part"))), assertNotNull(node.auth).json["capabilities"])
        assertEquals(listOf("node.placement.get", "feed.subscribe"), node.methods)
        node.assertDetached()
    }

    @Test
    fun stalePrimaryAndRejectedUnpairedOrMisdirectedSessionsCannotBeBorrowed() = runTest {
        val choice = choice()
        val selected = MutableStateFlow<PairedSiblingSelection?>(choice)
        val stale = SiblingNode(backgroundScope, target)
        assertNull(choice.attach<Unit>(selected, { false }, { stale }, { false }) { error("stale") })
        assertEquals(0, stale.dials)
        for (node in listOf(
            SiblingNode(backgroundScope, target).apply { accepted = false },
            SiblingNode(backgroundScope, source),
        )) {
            assertNull(choice.attach<Unit>(selected, { true }, { node }, { it == node.placement }) { error("unexpected admission") })
            assertTrue(node.methods.isEmpty())
            node.assertDetached()
        }
    }

    @Test
    fun aRepeatedSelectionOrLostAuthorizationDiscardsTheReplyAndClosesTheSession() = runTest {
        for (failure in listOf("reselect", "revoked", "denied", "primary")) {
            val selected = MutableStateFlow<PairedSiblingSelection?>(choice())
            var current = true
            val node = SiblingNode(backgroundScope, target)
            node.beforeReply = {
                when (failure) {
                    "reselect" -> selected.value = choice()
                    "revoked" -> node.link.close(NodeLinkClosure.PEER_REVOKED)
                    "denied" -> node.allowRead = false
                    "primary" -> current = false
                }
            }
            val result = checkNotNull(selected.value).attach<Unit>(selected, { current }, { node }, { true }) {
                error("stale or denied session")
            }
            assertNull(result, failure)
            assertEquals(1, node.dials)
            node.assertDetached()
        }
    }

    @Test
    fun disputedPlacementCannotOpenTheFeedAndADeniedFeedReadRetiresTheLease() = runTest {
        val choice = choice()
        val selected = MutableStateFlow<PairedSiblingSelection?>(choice)
        val disputed = SiblingNode(backgroundScope, target)
        assertNull(choice.attach<Unit>(selected, { true }, { disputed }, { false }) { error("no agreement") })
        assertEquals(listOf("node.placement.get"), disputed.methods)
        disputed.assertDetached()
        val denied = SiblingNode(backgroundScope, target)
        val result = choice.attach(selected, { true }, { denied }, { it == denied.placement }) {
            denied.allowRead = false
            it.call("feed.subscribe", params)
        }
        assertNull(result)
        assertEquals(listOf("node.placement.get", "feed.subscribe"), denied.methods)
        denied.assertDetached()
    }

    @Test
    fun cancellationDetachesAndCannotKeepTheLeaseAlive() = runTest {
        val node = SiblingNode(backgroundScope, target)
        val selected = MutableStateFlow<PairedSiblingSelection?>(choice())
        val acquired = CompletableDeferred<PairedSiblingLease>()
        val owner = launch {
            checkNotNull(selected.value).attach<Unit>(selected, { true }, { node }, { it == node.placement }) {
                acquired.complete(it)
                awaitCancellation()
            }
        }
        val lease = acquired.await()
        owner.cancelAndJoin()
        assertFalse(lease.isCurrent())
        node.assertDetached()
    }

    @Test
    fun callerFailurePropagatesAfterCleanup() = runTest {
        val node = SiblingNode(backgroundScope, target)
        val selected = MutableStateFlow<PairedSiblingSelection?>(choice())
        val failure = assertFailsWith<IllegalStateException> {
            checkNotNull(selected.value).attach<Unit>(selected, { true }, { node }, { it == node.placement }) { error("consumer failure") }
        }
        assertEquals("consumer failure", failure.message)
        node.assertDetached()
    }

    @Test
    fun directLinkClosureCannotWaitForMappedConnectionState() = runTest {
        val node = SiblingNode(backgroundScope, source)
        val dial = NodeSessionDialer(node, NodeAddress(source.value), backgroundScope)
            .dial(IrohConnectConfig("iroh://${source.value}", "", "test", "test"))
        try {
            val identity = checkNotNull(dial.pairedIdentity?.value)
            assertEquals(source.value, identity())
            node.link.close(NodeLinkClosure.PEER_REVOKED)
            assertNull(identity())
        } finally {
            dial.close("test")
        }
        node.assertDetached()
    }

    @Test
    fun primaryAuthenticationIsInvalidatedBeforeAnotherAuthIsSent() = runTest {
        val node = SiblingNode(backgroundScope, source)
        val dial = NodeSessionDialer(node, NodeAddress(source.value), backgroundScope)
            .dial(IrohConnectConfig("iroh://${source.value}", "", "test", "test"))
        try {
            val identity = assertNotNull(dial.pairedIdentity)
            assertEquals(source.value, identity.value?.invoke())
            val auth = async { dial.client.auth(AppServerCommand.Auth("new-auth", "")) }
            node.reauth.await()
            assertNull(identity.value)
            auth.cancelAndJoin()
        } finally {
            dial.close("test")
        }
        node.assertDetached()
    }
}

private class SiblingNode(scope: CoroutineScope, actual: HostId) : NodePeerAcceptor, NodeCarrier {
    private val carrier = InProcessNodeCarrier("sibling", NodePeerIdentity(actual.value), this, scope)
    var accepted = true
    val placement = buildJsonObject { put("node_id", "cc".repeat(32)) }
    var allowRead = true
    var beforeReply: suspend () -> Unit = {}
    val methods = mutableListOf<String>()
    val reauth = CompletableDeferred<Unit>()
    lateinit var link: NodePeerLink
    var auth: NodeFrame? = null
    var requested = ""
    var dials = 0

    override suspend fun dial(address: NodeAddress): NodeLink {
        dials++
        requested = address.value
        return carrier.dial(carrier.address)
    }

    override suspend fun serve(link: NodePeerLink) = kotlinx.coroutines.coroutineScope {
        this@SiblingNode.link = link
        launch {
            link.control.collect { request ->
                if (auth != null) {
                    reauth.complete(Unit)
                } else {
                    auth = request
                    link.sendControl(NodeFrame(buildJsonObject {
                        put("type", "auth_response")
                        put("request_id", request.requestId)
                        put("success", accepted)
                        put("capabilities", JsonArray(listOf(JsonPrimitive(ConversationFeedWire.CAPABILITY))))
                    }))
                }
            }
        }
        link.calls.collect { lane ->
            val request = lane.incoming.first()
            methods += (request.json["method"] as JsonPrimitive).content
            beforeReply()
            if (link.closure.value == null) {
                lane.send(NodeFrame(buildJsonObject {
                    put("type", "admin_rpc_response")
                    put("request_id", request.requestId)
                    put("success", allowRead)
                    if (allowRead) put("result", placement) else put("error", "permission_denied")
                }))
                lane.finishSending()
            }
        }
    }

    suspend fun push(agent: String, conversation: String) = link.push(NodeFrame(buildJsonObject {
        put("type", "feed_delta")
        put("agent_id", agent)
        put("conversation", conversation)
    }))

    suspend fun assertDetached() {
        link.closure.first { it != null }
        assertEquals(0, carrier.openCallLanes.value)
    }
}
