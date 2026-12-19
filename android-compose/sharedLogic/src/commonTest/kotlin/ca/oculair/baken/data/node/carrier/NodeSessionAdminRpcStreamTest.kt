package ca.oculair.baken.data.node.carrier

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A streamed `admin_rpc` over a session: every frame of a multi-frame call in order, and a cancel when the caller stops early. */
class NodeSessionAdminRpcStreamTest {
    @Test
    fun everyStreamedFrameArrivesInOrderThenTheCallEnds() = onNode { session, _ ->
        val frames = session.adminRpcStream(STREAMED, null).toList()
        assertEquals(
            List(STREAM_FRAMES) { "admin_rpc_stream" } + "admin_rpc_response",
            frames.map { it.type },
        )
        assertEquals((0 until STREAM_FRAMES).map { "$it" }, frames.dropLast(1).map { it.json["seq"]?.jsonPrimitive?.content })
    }

    @Test
    fun aCallerThatStopsEarlyCancelsTheCallOnTheNode() = onNode { session, node ->
        val first = session.adminRpcStream(ENDLESS, null).take(1).toList()
        assertEquals(listOf("admin_rpc_stream"), first.map { it.type })
        val cancel = node.cancelled.await()
        assertEquals("admin_rpc_cancel", cancel.type)
        assertEquals(node.endlessRequestId.await(), cancel.requestId, "the cancel names the call it ends")
        node.sendHalfFinished.await()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stalledCancelStillFinishesTheSendHalfAndLeavesTheSessionUsable() = runTest {
        val node = StreamingNode()
        val carrier = InProcessNodeCarrier("stream-node", NodePeerIdentity("node"), node, backgroundScope)
        val writes = mutableListOf<NodeFrame>()
        val stalled = object : NodeCarrier {
            override suspend fun dial(address: NodeAddress) = StalledCancelLink(carrier.dial(address), writes)
        }
        val request = NodeOpenRequest(carrier.address, NodeCredential.CarrierIdentity)
        val session = NodeSession.open(stalled, request, backgroundScope)
        try {
            val startedAt = testScheduler.currentTime
            session.adminRpcStream(ENDLESS, null).take(1).toList()
            node.sendHalfFinished.await()
            assertEquals(0, carrier.openCallLanes.value, "both halves of the cancelled lane were released")
            assertEquals(1.seconds.inWholeMilliseconds, testScheduler.currentTime - startedAt)
            assertEquals("admin_rpc_cancel", writes.single().type)
            assertEquals(node.endlessRequestId.await(), writes.single().requestId)
            assertEquals(false, node.cancelled.isCompleted, "only the half-close reached the node")

            val frames = session.adminRpcStream(STREAMED, null).take(STREAM_FRAMES + 1).toList()
            assertEquals("admin_rpc_response", frames.last().type)
            assertEquals(1, writes.size, "stopping at the final response must not cancel a completed call")
            assertEquals(0, carrier.openCallLanes.value, "both halves of the completed lane were released")
        } finally {
            session.close()
        }
    }

    @Test
    fun oneShotAndStreamedRepliesMustEchoTheExactStringIdBeforeDelivery() = runTest {
        val replies = listOf(
            """{"type":"admin_rpc_response","request_id":"stale","success":true,"result":"private"}""",
            """{"type":"admin_rpc_response","request_id":7,"success":true,"result":"private"}""",
            """{"type":"admin_rpc_response","success":false,"error":"private"}""",
            """{"type":"admin_rpc_response","request_id":"7","success":"true","result":"private"}""",
            """{"type":"admin_rpc_stream","request_id":"stale","seq":0,"data":"private"}""",
            """{"type":"admin_rpc_stream","request_id":7,"seq":0,"data":"private"}""",
            """{"type":"other","request_id":"7","data":"private"}""",
        )
        for (text in replies) {
            val node = StreamingNode(NodeFrame.decode(text))
            val carrier = InProcessNodeCarrier("bad-reply", NodePeerIdentity("node"), node, backgroundScope)
            val request = NodeOpenRequest(carrier.address, NodeCredential.CarrierIdentity)
            val session = NodeSession.open(carrier, request, backgroundScope) { "7" }
            try {
                val expected = NodeCarrierFailure.Refused(SCRIPTED, "malformed_admin_rpc_response")
                val oneShot = assertFailsWith<NodeCarrierException> { session.adminRpc(SCRIPTED, null) }
                assertEquals(expected, oneShot.failure)
                val visible = mutableListOf<NodeFrame>()
                val stream = assertFailsWith<NodeCarrierException> {
                    session.adminRpcStream(SCRIPTED, null).toList(visible)
                }
                assertEquals(expected, stream.failure)
                assertEquals(emptyList<NodeFrame>(), visible)
                assertEquals(0, carrier.openCallLanes.value)
                assertEquals(null, session.closure.value)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun aCorrelatedRefusalRemainsAnOrdinaryReply() = runTest {
        val reply = NodeFrame.decode(
            """{"type":"admin_rpc_response","request_id":"7","success":false,"error":"forbidden"}""",
        )
        val carrier = InProcessNodeCarrier("refusal", NodePeerIdentity("node"), StreamingNode(reply), backgroundScope)
        val request = NodeOpenRequest(carrier.address, NodeCredential.CarrierIdentity)
        val session = NodeSession.open(carrier, request, backgroundScope) { "7" }
        try {
            assertEquals(reply, session.adminRpc(SCRIPTED, null))
            assertEquals(listOf(reply), session.adminRpcStream(SCRIPTED, null).toList())
            assertEquals(0, carrier.openCallLanes.value)
        } finally {
            session.close()
        }
    }

    private class StalledCancelLink(
        private val link: NodeLink,
        private val writes: MutableList<NodeFrame>,
    ) : NodeLink by link {
        override suspend fun openCall(request: NodeFrame): NodeCallLane {
            val lane = link.openCall(request)
            return object : NodeCallLane by lane {
                override suspend fun send(frame: NodeFrame) {
                    writes += frame
                    delay(5.seconds)
                    lane.send(frame)
                }
            }
        }
    }

    private fun onNode(body: suspend (NodeSession, StreamingNode) -> Unit) = runTest(timeout = TIMEOUT) {
        withContext(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val node = StreamingNode()
                val carrier = InProcessNodeCarrier("stream-node", NodePeerIdentity("node"), node, scope)
                val session = NodeSession.open(carrier, NodeOpenRequest(carrier.address, NodeCredential.CarrierIdentity), scope)
                withTimeout(TIMEOUT) { body(session, node) }
            } finally {
                scope.cancel()
            }
        }
    }

    private companion object {
        const val STREAMED = "test.streamed"
        const val ENDLESS = "test.endless"
        const val SCRIPTED = "test.scripted"
        const val STREAM_FRAMES = 3
        val TIMEOUT = 20.seconds
    }

    /** Accepts auth; [STREAMED] writes [STREAM_FRAMES] stream frames and a response, [ENDLESS] streams until cancelled. */
    private class StreamingNode(private val scripted: NodeFrame? = null) : NodePeerAcceptor {
        val endlessRequestId = CompletableDeferred<String?>()
        val cancelled = CompletableDeferred<NodeFrame>()
        val sendHalfFinished = CompletableDeferred<Unit>()

        override suspend fun serve(link: NodePeerLink) = coroutineScope {
            launch { link.calls.collect { lane -> launch { answer(lane) } } }
            link.control.collect { frame ->
                if (frame.type == "auth") link.sendControl(authAccepted(frame.requestId.orEmpty()))
            }
        }

        private suspend fun answer(lane: NodeCallLane) {
            val request = lane.incoming.first()
            val requestId = request.requestId.orEmpty()
            when (request.json["method"]?.jsonPrimitive?.content) {
                SCRIPTED -> {
                    lane.send(checkNotNull(scripted))
                    lane.finishSending()
                }
                STREAMED -> {
                    repeat(STREAM_FRAMES) { lane.send(frame("admin_rpc_stream", requestId) { put("seq", it) }) }
                    lane.send(frame("admin_rpc_response", requestId) { put("success", true) })
                    lane.finishSending()
                }
                ENDLESS -> {
                    endlessRequestId.complete(requestId)
                    lane.send(frame("admin_rpc_stream", requestId) { put("seq", 0) })
                    // The lane's incoming already yielded the request; what follows is the shell's cancel, then its end.
                    val rest = lane.incoming.toList()
                    rest.firstOrNull()?.let(cancelled::complete)
                    lane.finishSending()
                    sendHalfFinished.complete(Unit)
                }
            }
        }

        private fun frame(type: String, requestId: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
            NodeFrame(
                buildJsonObject {
                    put("type", type)
                    put("request_id", requestId)
                    extra()
                },
            )

        private fun authAccepted(requestId: String) = NodeFrame(
            buildJsonObject {
                put("type", "auth_response")
                put("request_id", requestId)
                put("success", true)
                put("capabilities", JsonArray(emptyList()))
            },
        )
    }
}
