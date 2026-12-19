package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.errors.AdminRpcClientError
import ca.oculair.baken.data.pairing.join.InMemoryJoinNetwork
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.NearbyJoinWire
import ca.oculair.baken.data.pairing.join.JoinRefusalCode
import ca.oculair.baken.data.pairing.join.JoinRequestCodec
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Characterizes existing QR-host behavior against the proposed requester contract fixture. */
@OptIn(ExperimentalCoroutinesApi::class)
class NearbyJoinContractTest {
    private val fixture: kotlinx.serialization.json.JsonObject by lazy {
        val source = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { File(it, CONTRACT_PATH) }
            .firstOrNull(File::isFile)
            ?: error("missing $CONTRACT_PATH")
        Json.parseToJsonElement(source.readText()).jsonObject
    }

    @Test
    fun proposedFixtureIsValidAndDocumentsExistingQueueBounds() {
        assertEquals(1, fixture.getValue("schemaVersion").jsonPrimitive.int)
        assertEquals("meridian/join-request/1", fixture.getValue("protocol").jsonPrimitive.content)
        assertTrue(fixture.getValue("transport").jsonObject.getValue("requesterInitiated").jsonPrimitive.boolean)
        assertFalse(fixture.getValue("transport").jsonObject.getValue("hostOutboundDiscoverySupported").jsonPrimitive.boolean)
        val limits = fixture.getValue("limits").jsonObject
        assertEquals(PendingJoins.MAX_PENDING, limits.getValue("maxPending").jsonPrimitive.int)
        assertEquals(NearbyJoinQueue.MAX_UNSOLICITED_PENDING, limits.getValue("maxUnsolicitedPending").jsonPrimitive.int)
        assertEquals(1, limits.getValue("maxPerRequester").jsonPrimitive.int)
        assertEquals(PendingJoins.MAX_PER_APPROVER, limits.getValue("maxPerClaimant").jsonPrimitive.int)
        assertEquals(PendingJoins.MAX_REMEMBERED_NONCES, limits.getValue("maxRememberedNonces").jsonPrimitive.int)
        assertEquals(JoinPolicy.PENDING_TTL_SEC, limits.getValue("pendingTtlSec").jsonPrimitive.long)
        assertEquals(16, limits.getValue("nonceBytes").jsonPrimitive.int)
        val codecLimits = fixture.getValue("codecLimits").jsonObject
        assertEquals(NearbyJoinWire.MAX_REQUEST_BYTES, codecLimits.getValue("maxRequestBytes").jsonPrimitive.int)
        assertEquals(NearbyJoinWire.MAX_ACK_BYTES, codecLimits.getValue("maxAckBytes").jsonPrimitive.int)
        assertEquals(NearbyJoinWire.MAX_REQUEST_ID_CHARS, codecLimits.getValue("maxRequestIdChars").jsonPrimitive.int)
        val topics = fixture.getValue("events").jsonArray.map { it.jsonObject.getValue("topic").jsonPrimitive.content }
        assertEquals(setOf("pair.join.requests", "pair.join.claim"), topics.toSet())
    }

    private fun TestScope.pendingJoins(network: InMemoryJoinNetwork, pairing: IrohPairingService) =
        PendingJoins(
            network.dialer(JoinFixtures.host),
            pairing,
            { JoinFixtures.host },
            backgroundScope,
            { JoinFixtures.NOW_SEC * 1_000 },
        )

    @Test
    fun existingJoinValidationRejectsStaleAndReplayedFixtureCharacterizations() = runTest {
        val network = InMemoryJoinNetwork()
        val host = pendingJoins(network, IrohPairingService(InMemoryPairedPeerStore()))
        val approver = PendingJoins.Approver(
            TransportPeerId("aa".repeat(32)),
            setOf(IrohPeerCapabilities.ADMIN_FULL),
            null,
        )
        network.listen(JoinFixtures.browser)
        val link = JoinRequestCodec.encode(JoinFixtures.request)
        host.admit(link, approver)
        assertEquals(JoinRefusalCode.REPLAYED, refusal { host.admit(link, approver) })
        val expired = JoinFixtures.request.copy(createdAtSec = JoinFixtures.NOW_SEC - JoinPolicy.QR_TTL_SEC - JoinPolicy.CLOCK_SKEW_SEC - 1)
        assertEquals(JoinRefusalCode.EXPIRED, refusal { host.admit(JoinRequestCodec.encode(expired), approver) })
    }

    @Test
    fun existingJoinConfirmInheritsScopeAndNeverGrantsAdmin() = runTest {
        val network = InMemoryJoinNetwork()
        val pairing = IrohPairingService(InMemoryPairedPeerStore())
        val host = pendingJoins(network, pairing)
        val approver = PendingJoins.Approver(
            TransportPeerId("bb".repeat(32)),
            IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.DEVICES_APPROVE,
            setOf("agent-1"),
        )
        val browser = network.listen(JoinFixtures.browser)
        val started = host.admit(JoinRequestCodec.encode(JoinFixtures.request), approver)
        browser.accept().receive()
        val peer = host.confirm(started.pendingId, approver.nodeId, JoinAccess.DESKTOP)
        assertEquals(IrohPeerCapabilities.CHAT_ROLE, peer.capabilities)
        assertFalse(IrohPeerCapabilities.ADMIN_FULL in peer.capabilities)
        assertEquals(setOf("agent-1"), peer.agentIds)
        assertTrue(pairing.isPaired(JoinFixtures.browser.hex))
    }

    @Test
    fun existingJoinCancellationDoesNotAutoTrustTheBrowser() = runTest {
        val network = InMemoryJoinNetwork()
        val pairing = IrohPairingService(InMemoryPairedPeerStore())
        val host = pendingJoins(network, pairing)
        val approver = PendingJoins.Approver(TransportPeerId("aa".repeat(32)), setOf(IrohPeerCapabilities.ADMIN_FULL), null)
        val browser = network.listen(JoinFixtures.browser)
        val started = host.admit(JoinRequestCodec.encode(JoinFixtures.request), approver)
        val channel = browser.accept().also { it.receive() }
        assertTrue(host.cancel(started.pendingId, approver.nodeId))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
        assertFalse(pairing.isPaired(JoinFixtures.browser.hex))
    }

    private suspend fun refusal(block: suspend () -> Unit): JoinRefusalCode? =
        JoinRefusalCode.of((runCatching { block() }.exceptionOrNull() as? AdminRpcClientError)?.message)

    private companion object {
        const val CONTRACT_PATH = "docs/reference/contracts/nearby-join/nearby-join-request-v1.json"
    }
}
