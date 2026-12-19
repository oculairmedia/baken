package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.pairing.join.InMemoryJoinNetwork
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.NearbyJoinWire
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class NearbyJoinProtocolTest {
    private val nowMs = JoinFixtures.NOW_SEC * 1_000

    private inner class World(scope: TestScope) {
        val network = InMemoryJoinNetwork()
        val listener = network.listen(JoinFixtures.host)
        val queue = NearbyJoinQueue({ JoinFixtures.host }, { nowMs })
        val pairing = IrohPairingService(InMemoryPairedPeerStore(), nowMs = { nowMs })
        private val pending = PendingJoins(
            network.dialer(JoinFixtures.host),
            pairing,
            { JoinFixtures.host },
            scope.backgroundScope,
            { nowMs },
        )
        val coordinator = NearbyJoinCoordinator(queue, pending, pairing, scope.backgroundScope, { nowMs })
        val protocol = NearbyJoinProtocol(coordinator, { JoinFixtures.host }, requestTimeout = 1.seconds)

        suspend fun channel(): Pair<JoinChannel, JoinChannel> {
            val requester = network.dialer(JoinFixtures.browser).dial(JoinFixtures.host)
            return requester to listener.accept()
        }
    }

    @Test
    fun registersDedicatedNearbyProtocolAlpn() = runTest {
        val protocol = World(this).protocol

        assertTrue(protocol.alpn.contentEquals(NearbyJoinWire.PROTOCOL.encodeToByteArray()))
    }

    @Test
    fun validRequestIsQueuedAndAcknowledgedBeforeWelcome() = runTest {
        val world = World(this)
        val (requester, host) = world.channel()
        requester.send(requestText())

        world.protocol.handle(host, peer(JoinFixtures.browser))

        val acknowledgement = NearbyJoinWire.decodeAcknowledgement(checkNotNull(requester.receive()))
        assertEquals("nearby-1", acknowledgement?.requestId)
        assertEquals(1, world.queue.waiting)
        assertEquals(1, world.coordinator.retained)
    }

    @Test
    fun concurrentClaimCannotWriteWelcomeWhileAcknowledgementIsBlocked() = runTest {
        val world = World(this)
        val approver = JoinFixtures.otherHost
        val grants = IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.DEVICES_APPROVE
        world.pairing.admit(approver, "Phone", grants, setOf("agent-1"))
        val (requester, host) = world.channel()
        val release = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val blocked = object : JoinChannel by host {
            override suspend fun send(frame: String) {
                if (NearbyJoinWire.decodeAcknowledgement(frame) != null) release.await()
                writes += frame
                host.send(frame)
            }
        }
        requester.send(requestText())
        val handling = asyncProtocol { world.protocol.handle(blocked, peer(JoinFixtures.browser)) }
        runCurrent()
        val id = NearbyRequestId("nearby-1")
        val claim = async { world.coordinator.claim(id, peer(approver)) }
        runCurrent()
        assertTrue(world.queue.requests().isEmpty())
        assertTrue(writes.isEmpty())
        release.complete(Unit)
        handling.await()
        val claimed = claim.await()
        assertEquals("nearby-1", NearbyJoinWire.decodeAcknowledgement(writes.first())?.requestId)
        assertTrue(JoinFrame.decode(writes.last()) is JoinFrame.Welcome)
        world.coordinator.cancelClaim(id, peer(approver), claimed.started.hostNonce)
    }

    @Test
    fun failedAcknowledgementDropsRequestAndClosesChannel() = runTest {
        val world = World(this)
        val (requester, host) = world.channel()
        val broken = object : JoinChannel by host {
            override suspend fun send(frame: String) = error("write failed")
        }
        requester.send(requestText())
        assertFailsWith<IllegalStateException> { world.protocol.handle(broken, peer(JoinFixtures.browser)) }
        assertEquals(0, world.queue.waiting)
        assertEquals(0, world.coordinator.retained)
        assertEquals(null, requester.receive())
    }

    @Test
    fun transportAndWireRequesterMustBothMatch() = runTest {
        val world = World(this)
        val (requester, host) = world.channel()
        requester.send(requestText(requester = JoinFixtures.otherHost))

        assertFailsWith<IllegalStateException> {
            world.protocol.handle(host, peer(JoinFixtures.browser))
        }

        assertEquals(null, requester.receive())
        assertEquals(0, world.queue.waiting)
        assertEquals(0, world.coordinator.retained)
    }

    @Test
    fun requestMustSelectThisHost() = runTest {
        val world = World(this)
        val (requester, host) = world.channel()
        requester.send(requestText(host = JoinFixtures.otherHost))

        assertFailsWith<IllegalStateException> {
            world.protocol.handle(host, peer(JoinFixtures.browser))
        }

        assertEquals(null, requester.receive())
        assertEquals(0, world.queue.waiting)
    }

    @Test
    fun malformedOversizeAndEofFailClosed() = runTest {
        val frames = listOf("not json", "x".repeat(NearbyJoinWire.MAX_REQUEST_BYTES + 1), null)
        for (frame in frames) {
            val world = World(this)
            val (requester, host) = world.channel()
            if (frame == null) requester.close() else requester.send(frame)

            assertFailsWith<IllegalStateException> {
                world.protocol.handle(host, peer(JoinFixtures.browser))
            }
            assertEquals(0, world.queue.waiting)
            assertEquals(0, world.coordinator.retained)
        }
    }

    @Test
    fun timeoutAndCancellationCloseWithoutRetaining() = runTest {
        val timeoutWorld = World(this)
        val (timeoutRequester, timeoutHost) = timeoutWorld.channel()
        val timeout = asyncProtocol { timeoutWorld.protocol.handle(timeoutHost, peer(JoinFixtures.browser)) }
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(timeout.isCancelled)
        assertEquals(null, timeoutRequester.receive())
        assertEquals(0, timeoutWorld.queue.waiting)

        val cancelledWorld = World(this)
        val (cancelledRequester, cancelledHost) = cancelledWorld.channel()
        val cancelled = asyncProtocol { cancelledWorld.protocol.handle(cancelledHost, peer(JoinFixtures.browser)) }
        runCurrent()
        assertTrue(cancelled.isActive)
        cancelled.cancel(CancellationException("test cancellation"))
        runCurrent()
        assertEquals(null, cancelledRequester.receive())
        assertEquals(0, cancelledWorld.coordinator.retained)
    }

    private fun requestText(
        requester: JoinNodeId = JoinFixtures.browser,
        host: JoinNodeId = JoinFixtures.host,
    ): String = checkNotNull(
        NearbyJoinWire.encodeRequest(
            NearbyJoinWire.Request(
                requestId = "nearby-1",
                requester = requester,
                displayName = "Nearby Browser",
                host = host,
                nonce = JoinFixtures.nonce,
                createdAtSec = JoinFixtures.NOW_SEC,
                expiresAtSec = JoinFixtures.NOW_SEC + 90,
                requestedAccess = JoinAccess.DESKTOP,
            ),
        ),
    )

    private fun peer(nodeId: JoinNodeId) = TransportPeerId(nodeId.hex)

    private fun TestScope.asyncProtocol(block: suspend () -> Unit) = backgroundScope.async { block() }
}
