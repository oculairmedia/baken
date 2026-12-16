package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.controller.node.iroh.InMemoryPairedPeerStore
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.errors.AdminRpcClientError
import com.letta.mobile.data.pairing.join.JoinRefusalCode
import com.letta.mobile.data.pairing.join.InMemoryJoinNetwork
import com.letta.mobile.data.pairing.join.JoinAccess
import com.letta.mobile.data.pairing.join.JoinChannel
import com.letta.mobile.data.pairing.join.JoinFixtures
import com.letta.mobile.data.pairing.join.JoinFrame
import com.letta.mobile.data.pairing.join.JoinPolicy
import com.letta.mobile.data.transport.identity.TransportPeerId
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NearbyJoinCoordinatorTest {
    private var nowMs = JoinFixtures.NOW_SEC * 1_000
    private val claimant = TransportPeerId("aa".repeat(32))

    private inner class World(scope: TestScope) {
        val network = InMemoryJoinNetwork()
        val store = InMemoryPairedPeerStore()
        val pairing = IrohPairingService(store, nowMs = { nowMs })
        val queue = NearbyJoinQueue({ JoinFixtures.host }, { nowMs })
        val pending = PendingJoins(network.dialer(JoinFixtures.host), pairing, { JoinFixtures.host }, scope.backgroundScope, { nowMs })
        val coordinator = NearbyJoinCoordinator(queue, pending, pairing, scope.backgroundScope, { nowMs })

        init {
            pairing.admit(
                checkNotNull(com.letta.mobile.data.pairing.join.JoinNodeId.parse(claimant.value)),
                "Approver",
                IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.DEVICES_APPROVE,
                setOf("agent-1"),
            )
        }
    }

    private fun request() = NearbyJoinQueue.Request(
        requestId = NearbyRequestId("nearby-1"),
        requester = JoinFixtures.browser,
        selectedHost = JoinFixtures.host,
        nonce = JoinFixtures.nonce.text,
        createdAtSec = nowMs / 1_000,
        expiresAtSec = nowMs / 1_000 + 90,
        displayName = "Nearby Browser",
        requestedAccess = JoinAccess.DESKTOP,
    )

    private suspend fun World.enqueue() = network.dialer(JoinFixtures.host).dial(JoinFixtures.browser).also {
        coordinator.enqueue(request(), it)
    }

    @Test
    fun successfulClaimUsesCurrentGrantAndScopeOnSharedPendingPath() = runTest {
        val world = World(this)
        val requester = world.network.listen(JoinFixtures.browser)
        world.enqueue()
        val channel = requester.accept()
        world.coordinator.claim(NearbyRequestId("nearby-1"), claimant)
        assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)

        val peer = world.coordinator.confirm(NearbyRequestId("nearby-1"), claimant)

        assertEquals(IrohPeerCapabilities.CHAT_ROLE, peer.capabilities)
        assertEquals(setOf("agent-1"), peer.agentIds)
        assertEquals(JoinFrame.Admitted, JoinFrame.decode(checkNotNull(channel.receive())))
        assertEquals(0, world.coordinator.retained)
    }

    @Test
    fun emptyGrantRefusesAndClosesWelcomedChannel() = runTest {
        val world = World(this)
        world.pairing.setCapabilities(claimant.value, setOf(IrohPeerCapabilities.DEVICES_APPROVE))
        val listener = world.network.listen(JoinFixtures.browser)
        world.enqueue()
        val channel = listener.accept()
        world.coordinator.claim(NearbyRequestId("nearby-1"), claimant)
        assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)
        assertFailsWith<com.letta.mobile.data.controller.node.iroh.errors.AdminRpcClientError> {
            world.coordinator.confirm(NearbyRequestId("nearby-1"), claimant)
        }
        assertEquals(0, world.pending.waiting)
        assertEquals(0, world.coordinator.retained)
        assertEquals(0, world.queue.waiting)
        assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
        assertEquals(null, channel.receive())
    }

    @Test
    fun changingReviewedScopeRequiresANewComparison() = runTest {
        for (changed in listOf(emptySet(), setOf("agent-2"), setOf("agent-1", "agent-2"), null)) {
            val world = World(this)
            val listener = world.network.listen(JoinFixtures.browser)
            world.enqueue()
            val channel = listener.accept()
            world.coordinator.claim(NearbyRequestId("nearby-1"), claimant)
            assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)
            world.pairing.setAgentScope(claimant.value, changed)
            assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { world.coordinator.confirm(NearbyRequestId("nearby-1"), claimant) }
            assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
            assertEquals(0, world.pending.waiting)
            assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
        }
    }

    @Test
    fun revokedOrNarrowedClaimantCannotConfirmOrCancel() = runTest {
        val world = World(this)
        val requester = world.network.listen(JoinFixtures.browser)
        world.enqueue()
        requester.accept()
        world.coordinator.claim(NearbyRequestId("nearby-1"), claimant)
        world.pairing.setCapabilities(claimant.value, IrohPeerCapabilities.CHAT_ROLE)

        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { world.coordinator.confirm(NearbyRequestId("nearby-1"), claimant) }
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { world.coordinator.cancelClaim(NearbyRequestId("nearby-1"), claimant) }
        assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
    }

    @Test
    fun requesterCancellationClearsBeforeAndAfterClaim() = runTest {
        val before = World(this)
        val listener = before.network.listen(JoinFixtures.browser)
        before.enqueue()
        val channel = listener.accept()
        assertTrue(before.coordinator.cancelRequester(NearbyRequestId("nearby-1"), JoinFixtures.browser))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
        assertEquals(0, before.coordinator.retained)

        nowMs += 1_000
        val after = World(this)
        val second = after.network.listen(JoinFixtures.browser)
        after.coordinator.enqueue(
            request().copy(requestId = NearbyRequestId("nearby-2"), nonce = JoinFixtures.otherNonce.text),
            after.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser),
        )
        val claimedChannel = second.accept()
        after.coordinator.claim(NearbyRequestId("nearby-2"), claimant)
        claimedChannel.receive()
        assertTrue(after.coordinator.cancelRequester(NearbyRequestId("nearby-2"), JoinFixtures.browser))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(claimedChannel.receive())))
        assertEquals(0, after.pending.waiting)
        assertEquals(0, after.coordinator.retained)
    }

    @Test
    fun idleExpiryClosesWithoutAnotherApiCall() = runTest {
        val world = World(this)
        val listener = world.network.listen(JoinFixtures.browser)
        world.enqueue()
        val channel = listener.accept()

        nowMs += JoinPolicy.PENDING_TTL_SEC * 1_000
        advanceTimeBy(JoinPolicy.PENDING_TTL_SEC * 1_000)
        runCurrent()

        assertEquals(null, channel.receive())
        assertEquals(0, world.coordinator.retained)
        assertEquals(0, world.queue.waiting)
    }

    @Test
    fun stalledRefusalCannotPreventRequesterCleanup() = runTest {
        val world = World(this)
        val listener = world.network.listen(JoinFixtures.browser)
        val delegate = world.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser)
        val peer = listener.accept()
        val blocked = object : JoinChannel by delegate {
            override suspend fun send(frame: String) {
                assertEquals(JoinFrame.Refused, JoinFrame.decode(frame))
                kotlinx.coroutines.awaitCancellation()
            }
        }
        world.coordinator.enqueue(request(), blocked)
        val cancelled = async { world.coordinator.cancelRequester(request().requestId, JoinFixtures.browser) }
        runCurrent()
        assertFalse(cancelled.isCompleted)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertTrue(cancelled.await())
        assertEquals(null, peer.receive())
        assertEquals(0, world.coordinator.retained)
        assertEquals(0, world.queue.waiting)
    }

    @Test
    fun claimKeepsOriginalInboundExpiryWhileWelcomeIsBlocked() = runTest {
        val world = World(this)
        world.network.listen(JoinFixtures.browser)
        val delegate = world.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser)
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        val blocked = object : JoinChannel by delegate {
            override suspend fun send(frame: String) {
                sendEntered.complete(Unit)
                releaseSend.await()
                delegate.send(frame)
            }
        }
        world.coordinator.enqueue(request(), blocked)
        val claiming = async {
            assertFailsWith<AdminRpcClientError> { world.coordinator.claim(NearbyRequestId("nearby-1"), claimant) }
        }
        sendEntered.await()
        nowMs += 90_000
        advanceTimeBy(90_000)
        runCurrent()
        assertTrue(claiming.isCompleted)
        releaseSend.complete(Unit)
        assertEquals(JoinRefusalCode.EXPIRED, JoinRefusalCode.of(claiming.await().message))
        assertEquals(0, world.coordinator.retained)
        assertEquals(0, world.queue.waiting)
        assertEquals(0, world.pending.waiting)
    }

    @Test
    fun lateClaimDoesNotRestartApprovalWindow() = runTest {
        val world = World(this)
        val listener = world.network.listen(JoinFixtures.browser)
        world.enqueue()
        val channel = listener.accept()
        advanceTimeBy(89_000)
        nowMs += 89_000
        world.coordinator.claim(NearbyRequestId("nearby-1"), claimant)
        assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)
        runCurrent()
        nowMs += 1_000
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, world.pending.waiting)
        assertEquals(0, world.coordinator.retained)
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
    }

    @Test
    fun mismatchReclaimsCoordinatorAndQueueOwnership() = runTest {
        val world = World(this)
        val listener = world.network.listen(JoinFixtures.browser)
        world.enqueue()
        val channel = listener.accept()
        world.coordinator.claim(NearbyRequestId("nearby-1"), claimant)
        assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)

        channel.send(JoinFrame.encode(JoinFrame.Mismatch))
        runCurrent()

        assertEquals(0, world.coordinator.retained)
        assertEquals(0, world.queue.waiting)
        assertEquals(0, world.pending.waiting)
    }

    @Test
    fun expiryReapsRetainedStateAndRefusesLateClaim() = runTest {
        val world = World(this)
        val listener = world.network.listen(JoinFixtures.browser)
        world.enqueue()
        val channel = listener.accept()
        assertEquals(1, world.coordinator.retained)
        nowMs += JoinPolicy.PENDING_TTL_SEC * 1_000
        world.coordinator.cleanupExpired()
        assertEquals(null, channel.receive())
        assertEquals(0, world.coordinator.retained)
        assertResult(NearbyJoinQueue.Result.EXPIRED) { world.coordinator.claim(NearbyRequestId("nearby-1"), claimant) }
    }

    private suspend fun assertResult(expected: NearbyJoinQueue.Result, block: suspend () -> Unit) {
        val error = assertFailsWith<NearbyJoinQueue.NearbyJoinQueueException> { block() }
        assertEquals(expected, error.result)
    }
}
