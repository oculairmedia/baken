package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.controller.node.FakeAppServerController
import ca.oculair.baken.data.controller.node.iroh.HealthAdminHandlers
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeCarrierWire
import ca.oculair.baken.data.node.carrier.NodeCredential
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.node.carrier.NodeOpenRequest
import ca.oculair.baken.data.node.carrier.NodeSession
import ca.oculair.baken.data.node.serveIrohCarrierLink
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.loopbackHostBinding
import ca.oculair.baken.data.transport.iroh.release
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryRecorder
import computer.iroh.Endpoint
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * A [NodeSession] over [IrohNodeCarrier] against an Iroh host as it runs ([IrohNodeEndpoint], serving its accepted
 * connections as Iroh carrier links): the carrier changes no frame, so the host accepts the session's `auth`,
 * answers `admin_rpc` on call lanes, refuses a wrong token, and sees a detach as an ordinary close.
 *
 * Real QUIC over 127.0.0.1 only: the host and the shell both bind the loopback interface with relays disabled and no n0
 * address publishing or lookup, and the shell dials the loopback socket the host's ticket names, so it runs in the
 * default `:sharedLogic:jvmTest`.
 */
class IrohNodeCarrierCompatibilityTest {
    @Test
    fun incomingSessionReportsSelectedPathAlongsideFinalPacketStats() = onHost { host, carrier, scope ->
        val socket = host.addr().directAddresses().first { it.startsWith("127.0.0.1:") }
        val address = NodeAddress("iroh://${host.nodeIdHex()}@$socket")
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val session = NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.Token(TOKEN)), scope)
            session.close()
            fun closed() = recorder.snapshot().firstOrNull { it.tag == "IrohNode" && it.name == "connection.closed" }
            withTimeout(5.seconds) { while (closed() == null) delay(10) }
            val attrs = checkNotNull(closed()).attrs
            assertEquals("direct", attrs["initialPathKind"].toString())
            assertEquals("direct", attrs["lastSelectedPathKind"].toString())
            assertEquals("0", attrs["pathKindChanges"].toString())
            assertTrue("lostPackets" in attrs)
            for (tag in listOf("IrohNode", "IrohTransport")) {
                val selected = recorder.snapshot().first { it.tag == tag && it.name == "path.timeline" }
                assertEquals("direct", selected.attrs["pathKind"].toString())
                // Iroh can migrate to its IPv6 socket even after an IPv4-only dial.
                val family = selected.attrs.getValue("addressType").toString()
                assertTrue(family in setOf("ipv4", "ipv6"), "direct link must report an IP family: $family")
                val end = recorder.snapshot().first { it.tag == tag && it.name == "path.ended" }
                assertEquals(selected.attrs.getValue("linkNumber"), end.attrs.getValue("linkNumber"))
                val elapsed = end.attrs.getValue("elapsedMs").toString().toLong()
                assertTrue(elapsed in 0..TEST_TIMEOUT.inWholeMilliseconds)
                assertTrue(end.attrs.getValue("epochMs").toString().toLong() > 0)
            }
        }
    }

    @Test
    fun aNodeSessionOverTheIrohCarrierTalksToAnExistingHostUnchanged() = onHost { host, carrier, scope ->
        val address = NodeAddress("iroh://${host.ticketString()}")
        val session = NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.Token(TOKEN)), scope)

        assertEquals(host.nodeIdHex(), session.node.value, "the carrier reports the host's verified endpoint id")
        assertTrue(session.capabilities.supports(NodeCarrierWire.FRAME_PART_CAPABILITY), "host capabilities: ${session.capabilities}")

        val health = session.adminRpc("health.check", null)
        assertEquals(NodeCarrierWire.ADMIN_RPC_RESPONSE, health.type)
        assertEquals(true, (health.json[NodeCarrierWire.SUCCESS] as? JsonPrimitive)?.booleanOrNull, "health.check: ${health.json}")
        assertTrue((health.json[NodeCarrierWire.RESULT] as? JsonObject)?.containsKey("status") == true, "health.check: ${health.json}")

        val unknown = session.adminRpc("no.such.method", null)
        assertEquals(false, (unknown.json[NodeCarrierWire.SUCCESS] as? JsonPrimitive)?.booleanOrNull, "unknown method: ${unknown.json}")

        session.close()
        assertEquals(NodeLinkClosure.NORMAL, session.closure.value)
    }

    @Test
    fun theHostRefusesAWrongTokenOverTheIrohCarrier() = onHost { host, carrier, scope ->
        val address = NodeAddress("iroh://${host.ticketString()}")
        val failure = runCatching {
            NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.Token("wrong-$TOKEN")), scope)
        }.exceptionOrNull()
        assertTrue((failure as? NodeCarrierException)?.failure is NodeCarrierFailure.AuthRejected, "open failed with $failure")
    }

    private fun onHost(body: suspend (IrohNodeEndpoint, IrohNodeCarrier, CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = IrohNodeEndpoint(
            binding = loopbackHostBinding(),
            appServerLinks = ::serveIrohCarrierLink,
            scope = scope,
            authPolicy = IrohAuthPolicy.BearerToken(TOKEN),
        )
        HealthAdminHandlers.register(host.adminRpcRouter, FakeAppServerController())
        var shell: Endpoint? = null
        try {
            withTimeout(TEST_TIMEOUT) {
                val client = bindLoopbackEndpoint().also { shell = it }
                host.create()
                host.start(FakeAppServerController())
                body(host, IrohNodeCarrier(client, scope, connectTimeout = DIAL_TIMEOUT), scope)
            }
        } finally {
            withTimeoutOrNull(TEARDOWN_TIMEOUT) {
                shell?.release()
                host.shutdown()
            }
            scope.cancel()
        }
    }

    private companion object {
        /** A fresh bearer token per run; nothing outside this test knows it. */
        val TOKEN: String = UUID.randomUUID().toString().replace("-", "")
        val TEST_TIMEOUT = 30.seconds
        val DIAL_TIMEOUT = 10.seconds
        val TEARDOWN_TIMEOUT = 10.seconds
    }
}
