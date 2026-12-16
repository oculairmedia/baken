package com.letta.mobile.data.node.control

import com.letta.mobile.data.node.carrier.InProcessNodeCarrier
import com.letta.mobile.data.node.carrier.NodeCarrierException
import com.letta.mobile.data.node.carrier.NodeCarrierFailure
import com.letta.mobile.data.node.carrier.NodeCarrierWire
import com.letta.mobile.data.node.carrier.NodeCredential
import com.letta.mobile.data.node.carrier.NodeFrame
import com.letta.mobile.data.node.carrier.NodeLinkClosure
import com.letta.mobile.data.node.carrier.NodeOpenRequest
import com.letta.mobile.data.node.carrier.NodePeerAcceptor
import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.node.carrier.NodePeerLink
import com.letta.mobile.data.node.carrier.NodeSession
import com.letta.mobile.data.teleport.TeleportProbe
import com.letta.mobile.data.teleport.TeleportProbeResponse
import com.letta.mobile.data.teleport.TeleportRuntimeScope
import com.letta.mobile.data.teleport.TeleportWire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class NodeSessionProbeTest {
    private val runtime = TeleportRuntimeScope("agent", "conversation", "acting-user")

    @Test
    fun onlyTheCorrelatedControlReplyCounts() = runTest {
        val session = session("teleport") { probe ->
            push(probe.answer(supported = false))
            sendControl(probe.copy(requestId = "unrelated").answer(supported = false))
            sendControl(probe.answer(supported = true))
        }
        val probe = TeleportProbe(session.nextRequestId(), runtime)
        val answer = session.probeTeleport(probe).getOrThrow()
        assertEquals(probe.requestId, answer.requestId)
        assertEquals(runtime, answer.runtime)
        assertTrue(answer.supported)
    }

    @Test
    fun identityMismatchOrUnsupportedGuaranteesYieldNoEvidence() = runTest {
        val session = session { probe ->
            val frame = when (probe.requestId) {
                "scope" -> probe.copy(runtime = runtime.copy(actingUserId = null)).answer(supported = false)
                "claims" -> probe.answer(supported = false, drains = true)
                else -> probe.answer(supported = true)
            }
            sendControl(frame)
        }
        for (id in listOf("scope", "claims", "unadvertised")) {
            assertTrue(session.probeTeleport(TeleportProbe(id, runtime)).isFailure, id)
        }
    }

    @Test
    fun cancellingAMismatchedReplyWaitKeepsTheSessionUsable() = runTest {
        val session = session { probe ->
            val reply = if (probe.requestId == "first") probe.copy(requestId = "stale") else probe
            sendControl(reply.answer(supported = false))
        }
        assertNull(withTimeoutOrNull(1.seconds) { session.probeTeleport(TeleportProbe("first", runtime)) })
        val next = session.probeTeleport(TeleportProbe("second", runtime)).getOrThrow()
        assertEquals("second", next.requestId)
    }

    @Test
    fun revocationInvalidatesAnAlreadyQueuedReply() = runTest {
        val session = session { probe ->
            sendControl(probe.answer(supported = false))
            close(NodeLinkClosure.PEER_REVOKED)
        }
        val failure = session.probeTeleport(TeleportProbe(session.nextRequestId(), runtime)).exceptionOrNull()
        assertEquals(NodeCarrierFailure.Closed(NodeLinkClosure.PEER_REVOKED), (failure as? NodeCarrierException)?.failure)
    }

    private suspend fun TestScope.session(
        vararg advertised: String,
        respond: suspend NodePeerLink.(TeleportProbe) -> Unit,
    ): NodeSession {
        val features = JsonArray(advertised.map { JsonPrimitive(it) })
        val peer = NodePeerAcceptor { link ->
            link.control.collect { frame ->
                if (frame.type == NodeCarrierWire.AUTH) {
                    link.sendControl(frame.accepted(features))
                } else {
                    link.respond(TeleportWire.decodeCommand(frame.encode()) as TeleportProbe)
                }
            }
        }
        val carrier = InProcessNodeCarrier("probe", NodePeerIdentity("node"), peer, backgroundScope)
        return NodeSession.open(carrier, NodeOpenRequest(carrier.address, NodeCredential.CarrierIdentity), backgroundScope)
    }

    private fun NodeFrame.accepted(features: JsonArray) = NodeFrame(
        buildJsonObject {
            put(NodeCarrierWire.TYPE, NodeCarrierWire.AUTH_RESPONSE)
            put(NodeCarrierWire.REQUEST_ID, checkNotNull(requestId))
            put(NodeCarrierWire.SUCCESS, true)
            put(NodeCarrierWire.CAPABILITIES, features)
        },
    )

    private fun TeleportProbe.answer(supported: Boolean, drains: Boolean = false): NodeFrame {
        val answer = TeleportProbeResponse(
            requestId, runtime, supported, drains, idempotentContinuation = false, transfersTerminalConsumers = false,
        )
        return NodeFrame(TeleportWire.encodeFrame(answer))
    }
}
