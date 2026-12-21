package ca.oculair.baken.data.node.attach

import ca.oculair.baken.data.node.carrier.LoopbackNodeCarrier
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeCredential
import ca.oculair.baken.data.node.carrier.NodeFrame
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.node.carrier.NodeOpenRequest
import ca.oculair.baken.data.node.carrier.NodePeerAcceptor
import ca.oculair.baken.data.node.carrier.NodePeerLink
import ca.oculair.baken.data.node.carrier.NodeSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Counts call lanes received by the peer rather than invocations of a repository mock. */
class ReconnectReadCostTest {
    private val request = NodeOpenRequest(LoopbackNodeCarrier.ADDRESS, NodeCredential.CarrierIdentity)

    @Test
    fun concurrentStartupReadersShareOneCallPerMethodOnEachNewLink() = runTest {
        val node = CountingNode()
        val carrier = LoopbackNodeCarrier(node, backgroundScope)
        val methods = listOf("agent.list", "plugins.list", "tool.list", "permission_mode.get", "voice.setup.get")
        repeat(5) { index ->
            val session = NodeSession.open(carrier, request, backgroundScope)
            val transport = NodeSessionAppServerTransport(session, backgroundScope)
            val calls = methods.flatMap { method ->
                List(4) { async { transport.adminRpc(method, "/v1/admin", null) } }
            }
            assertEquals(20, calls.awaitAll().count { it.success })
            assertEquals(methods.associateWith { index + 1 }, node.received.groupingBy { it }.eachCount())
            delay(3.seconds)
            carrier.sever()
            assertEquals(NodeLinkClosure.LOST, session.closure.value)
        }
    }

    @Test
    fun dialTeardownIsCarrierLossForAStillActiveReader() = runTest {
        val node = CountingNode()
        val session = NodeSession.open(LoopbackNodeCarrier(node, backgroundScope), request, backgroundScope)
        val dial = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val transport = NodeSessionAppServerTransport(session, dial)
        val reader = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<NodeCarrierException> { transport.adminRpc("agent.list", "/v1/agents", null) }
        }
        dial.cancel()
        assertEquals(NodeCarrierFailure.Closed(NodeLinkClosure.LOST), reader.await().failure)
        session.close()
    }

    @Test
    fun differentPagesWritesSubscriptionsAndLaterRefreshesAreIndependent() = runTest {
        val node = CountingNode()
        val session = NodeSession.open(LoopbackNodeCarrier(node, backgroundScope), request, backgroundScope)
        val transport = NodeSessionAppServerTransport(session, backgroundScope)
        listOf(0, 50).flatMap { offset ->
            listOf(
                async { transport.adminRpc("agent.list", "/v1/agents?offset=$offset", null) },
                async { transport.adminRpc("agent.update", "/v1/agents", null) },
                async { transport.adminRpc("feed.subscribe", "/v1/feed", null) },
            )
        }.awaitAll()
        transport.adminRpc("agent.list", "/v1/agents?offset=0", null)
        assertEquals(mapOf("agent.list" to 3, "agent.update" to 2, "feed.subscribe" to 2), node.received.groupingBy { it }.eachCount())
        session.close()
    }

    @Test
    fun restrictedDialNeverSendsDeniedReadsAndNewGrantsApplyOnRedial() = runTest {
        val node = CountingNode()
        val carrier = LoopbackNodeCarrier(node, backgroundScope)
        val methods = listOf("plugins.list", "tool.list", "mailbox.list")
        for (allowed in listOf(emptyList(), listOf("tool.list"), methods)) {
            node.granted = allowed
            node.received.clear()
            val session = NodeSession.open(carrier, request, backgroundScope)
            val transport = NodeSessionAppServerTransport(session, backgroundScope)
            for (method in methods) {
                val response = transport.adminRpc(method, "/v1/admin", null)
                assertEquals(method in allowed, response.success)
            }
            assertEquals(allowed, node.received)
            session.close()
        }
    }

    @Test
    fun legacyHostIsProbedOncePerDeniedMethodAndDialButScopeErrorsAreNotCached() = runTest {
        val node = CountingNode()
        val carrier = LoopbackNodeCarrier(node, backgroundScope)
        repeat(2) {
            val session = NodeSession.open(carrier, request, backgroundScope)
            val transport = NodeSessionAppServerTransport(session, backgroundScope)
            node.received.clear()
            node.denied = true
            repeat(3) { assertEquals("forbidden", transport.adminRpc("plugins.list", "/v1/plugins", null).error) }
            assertEquals(listOf("plugins.list"), node.received)
            node.scopeOnly = true
            repeat(2) { assertEquals("forbidden", transport.adminRpc("tool.list", "/v1/tools", null).error) }
            assertEquals(listOf("plugins.list", "tool.list", "tool.list"), node.received)
            node.scopeOnly = false
            session.close()
        }
    }

    private class CountingNode : NodePeerAcceptor {
        var granted: List<String>? = null
        var denied = false
        var scopeOnly = false
        val received = mutableListOf<String>()

        override suspend fun serve(link: NodePeerLink) {
            link.sendControl(reply(link.control.first(), "auth_response"))
            link.calls.collect { lane ->
                val frame = lane.incoming.first()
                received += frame.json.getValue("method").jsonPrimitive.content
                lane.send(reply(frame, "admin_rpc_response"))
                lane.finishSending()
            }
        }

        private fun reply(frame: NodeFrame, type: String) = NodeFrame(buildJsonObject {
            put("type", type)
            put("request_id", frame.requestId)
            val refused = denied && type != "auth_response"
            put("success", !refused)
            if (type == "auth_response") granted?.let { putJsonArray("startup_reads_v1") { it.forEach { name -> add(name) } } }
            if (refused) {
                put("error", "forbidden")
                if (!scopeOnly) put("capability", "admin.full")
            }
        })
    }
}
