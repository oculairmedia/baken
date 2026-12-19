package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.errors.AdminRpcClientError
import ca.oculair.baken.data.pairing.join.JoinRefusalCode
import ca.oculair.baken.data.pairing.join.InMemoryJoinNetwork
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.transport.identity.TransportPeerId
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
import kotlin.test.assertIs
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
                checkNotNull(ca.oculair.baken.data.pairing.join.JoinNodeId.parse(claimant.value)),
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

    private suspend fun World.enqueue() =
        coordinator.enqueue(request(), network.dialer(JoinFixtures.host).dial(JoinFixtures.browser))

    @Test
    fun successfulClaimUsesCurrentGrantAndScopeOnSharedPendingPath() = runTest {
        for (authorization in listOf(IrohPeerCapabilities.DEVICES_APPROVE, IrohPeerCapabilities.ADMIN_FULL)) {
            val world = World(this)
            world.pairing.setCapabilities(claimant.value, IrohPeerCapabilities.CHAT_ROLE + authorization)
            val requester = world.network.listen(JoinFixtures.browser)
            val id = world.enqueue().requestId
            val channel = requester.accept()
            val nonce = world.coordinator.claim(id, claimant).started.hostNonce
            assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)

            val peer = world.coordinator.confirm(id, claimant, nonce)

            assertEquals(IrohPeerCapabilities.CHAT_ROLE, peer.capabilities)
            assertEquals(setOf("agent-1"), peer.agentIds)
            assertEquals(JoinFrame.Admitted("chat", listOf("agent-1")), JoinFrame.decode(checkNotNull(channel.receive())))
            assertEquals(0, world.coordinator.retained)
        }
    }

    @Test
    fun theApproverChoosesTheAccessAndItStaysCappedAtTheApproversOwn() = runTest {
        // The requester asked for desktop; the approver picks Chat only, or Everything (the desktop role).
        val desktopApprover = IrohPeerCapabilities.DEFAULT_DESKTOP_ROLE + IrohPeerCapabilities.DEVICES_APPROVE
        val chatApprover = IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.DEVICES_APPROVE
        val cases = listOf(
            Triple(desktopApprover, JoinAccess.CHAT, IrohPeerCapabilities.CHAT_ROLE),
            Triple(desktopApprover, JoinAccess.DESKTOP, IrohPeerCapabilities.DEFAULT_DESKTOP_ROLE),
            // Everything grants no more than the approver holds itself; a nearby join never lends admin.full.
            Triple(chatApprover, JoinAccess.DESKTOP, IrohPeerCapabilities.CHAT_ROLE),
            Triple(IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.ADMIN_FULL, JoinAccess.DESKTOP, IrohPeerCapabilities.CHAT_ROLE),
        )
        for ((approverGrant, chosen, granted) in cases) {
            val world = World(this)
            world.pairing.setCapabilities(claimant.value, approverGrant)
            val requester = world.network.listen(JoinFixtures.browser)
            val id = world.enqueue().requestId
            val channel = requester.accept()
            val nonce = world.coordinator.claim(id, claimant).started.hostNonce
            assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)

            val peer = world.coordinator.confirm(id, claimant, NearbyJoinCoordinator.Decision(nonce, chosen))

            assertEquals(granted, peer.capabilities, "$approverGrant choosing $chosen")
            // The device is told the role it actually holds, which is what it may say on "You're in".
            val told = assertIs<JoinFrame.Admitted>(JoinFrame.decode(checkNotNull(channel.receive())))
            assertEquals(if (granted == IrohPeerCapabilities.CHAT_ROLE) "chat" else "desktop", told.access)
        }
    }

    @Test
    fun pickedAgentsNarrowAnAlreadyPairedDeviceAndNeverWidenIt() = runTest {
        val world = World(this)
        world.pairing.setAgentScope(claimant.value, setOf("agent-1", "agent-2"))
        world.pairing.admit(JoinFixtures.browser, "Phone", IrohPeerCapabilities.CHAT_ROLE, setOf("agent-1", "agent-2"))
        val requester = world.network.listen(JoinFixtures.browser)
        val id = world.enqueue().requestId
        val channel = requester.accept()
        val nonce = world.coordinator.claim(id, claimant).started.hostNonce
        assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)

        val decision = NearbyJoinCoordinator.Decision(nonce, JoinAccess.CHAT, setOf("agent-1", "agent-9"))
        val peer = world.coordinator.confirm(id, claimant, decision)

        assertEquals(setOf("agent-1"), peer.agentIds)
        assertEquals(setOf("agent-1"), world.pairing.peer(JoinFixtures.browser.hex)?.agentIds)
        assertEquals(JoinFrame.Admitted("chat", listOf("agent-1")), JoinFrame.decode(checkNotNull(channel.receive())))
    }

    @Test
    fun emptyGrantRefusesAndClosesWelcomedChannel() = runTest {
        for (authorization in listOf(IrohPeerCapabilities.DEVICES_APPROVE, IrohPeerCapabilities.ADMIN_FULL)) {
            val world = World(this)
            world.pairing.setCapabilities(claimant.value, setOf(authorization))
            val listener = world.network.listen(JoinFixtures.browser)
            val id = world.enqueue().requestId
            val channel = listener.accept()
            val nonce = world.coordinator.claim(id, claimant).started.hostNonce
            assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)
            val refusal = assertFailsWith<AdminRpcClientError> { world.coordinator.confirm(id, claimant, nonce) }
            assertEquals(JoinRefusalCode.NOT_ALLOWED, JoinRefusalCode.of(refusal.message))
            assertEquals(0, world.pending.waiting)
            assertEquals(0, world.coordinator.retained)
            assertEquals(0, world.queue.waiting)
            assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
            assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
            assertEquals(null, channel.receive())
        }
    }

    @Test
    fun changingReviewedScopeRequiresANewComparison() = runTest {
        for (changed in listOf(emptySet(), setOf("agent-2"), setOf("agent-1", "agent-2"), null)) {
            val world = World(this)
            val listener = world.network.listen(JoinFixtures.browser)
            world.enqueue()
            val channel = listener.accept()
            val nonce = world.coordinator.claim(NearbyRequestId("nearby-1"), claimant).started.hostNonce
            assertTrue(JoinFrame.decode(checkNotNull(channel.receive())) is JoinFrame.Welcome)
            world.pairing.setAgentScope(claimant.value, changed)
            assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { world.coordinator.confirm(NearbyRequestId("nearby-1"), claimant, nonce) }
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
        val nonce = world.coordinator.claim(NearbyRequestId("nearby-1"), claimant).started.hostNonce
        world.pairing.setCapabilities(claimant.value, IrohPeerCapabilities.CHAT_ROLE)

        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { world.coordinator.confirm(NearbyRequestId("nearby-1"), claimant, nonce) }
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { world.coordinator.cancelClaim(NearbyRequestId("nearby-1"), claimant, nonce) }
        assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
    }

    @Test
    fun aLateRequesterCancellationCannotRemoveAReusedRequest() = runTest {
        val world = World(this)
        val listener = world.network.listen(JoinFixtures.browser)
        val first = world.enqueue()
        val originalChannel = listener.accept()
        assertTrue(world.coordinator.cancelRequester(first, JoinFixtures.browser))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(originalChannel.receive())))

        nowMs += NearbyJoinQueue.REQUESTER_COOLDOWN_MS
        val replacement = world.coordinator.enqueue(
            request().copy(nonce = JoinFixtures.otherNonce.text),
            world.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser),
        )
        val replacementChannel = listener.accept()
        assertFalse(world.coordinator.cancelRequester(first, JoinFixtures.browser))
        assertEquals(1, world.coordinator.retained)
        assertTrue(world.coordinator.cancelRequester(replacement, JoinFixtures.browser))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(replacementChannel.receive())))
        assertEquals(0, world.coordinator.retained)
    }

    @Test
    fun requesterCancellationClearsBeforeAndAfterClaim() = runTest {
        val before = World(this)
        val listener = before.network.listen(JoinFixtures.browser)
        val first = before.enqueue()
        val channel = listener.accept()
        assertTrue(before.coordinator.cancelRequester(first, JoinFixtures.browser))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
        assertEquals(0, before.coordinator.retained)

        nowMs += 1_000
        val after = World(this)
        val second = after.network.listen(JoinFixtures.browser)
        val next = after.coordinator.enqueue(
            request().copy(requestId = NearbyRequestId("nearby-2"), nonce = JoinFixtures.otherNonce.text),
            after.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser),
        )
        val claimedChannel = second.accept()
        after.coordinator.claim(NearbyRequestId("nearby-2"), claimant)
        claimedChannel.receive()
        assertTrue(after.coordinator.cancelRequester(next, JoinFixtures.browser))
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
        val queued = world.coordinator.enqueue(request(), blocked)
        val cancelled = async { world.coordinator.cancelRequester(queued, JoinFixtures.browser) }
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
    fun expiredDecisionCannotConfirmOrCancelAReplacementDuringRefusal() = runTest {
        for (confirm in listOf(true, false)) {
            val world = World(this)
            val listener = world.network.listen(JoinFixtures.browser)
            val delegate = world.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser)
            val refusing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val blocked = object : JoinChannel by delegate {
                override suspend fun send(frame: String) {
                    if (JoinFrame.decode(frame) == JoinFrame.Refused) {
                        refusing.complete(Unit)
                        release.await()
                    }
                    delegate.send(frame)
                }
            }
            val id = world.coordinator.enqueue(request(), blocked).requestId
            val old = listener.accept()
            val firstNonce = world.coordinator.claim(id, claimant).started.hostNonce
            assertTrue(JoinFrame.decode(checkNotNull(old.receive())) is JoinFrame.Welcome)
            runCurrent()
            nowMs += JoinPolicy.PENDING_TTL_SEC * 1_000 + NearbyJoinQueue.REQUESTER_COOLDOWN_MS
            val decision = async {
                if (confirm) {
                    assertResult(NearbyJoinQueue.Result.EXPIRED) { world.coordinator.confirm(id, claimant, firstNonce) }
                } else {
                    assertFalse(world.coordinator.cancelClaim(id, claimant, firstNonce))
                }
            }
            refusing.await()
            world.coordinator.enqueue(
                request().copy(nonce = JoinFixtures.otherNonce.text),
                world.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser),
            )
            val replacement = listener.accept()
            val nextNonce = world.coordinator.claim(id, claimant).started.hostNonce
            assertTrue(JoinFrame.decode(checkNotNull(replacement.receive())) is JoinFrame.Welcome)
            release.complete(Unit)
            decision.await()
            assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(old.receive())))
            assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
            assertEquals(1, world.pending.waiting)
            // Even a decision received only after the replacement was claimed carries the old proof.
            assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { world.coordinator.confirm(id, claimant, firstNonce) }
            assertFalse(world.coordinator.cancelClaim(id, claimant, firstNonce))
            assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
            assertTrue(world.coordinator.cancelClaim(id, claimant, nextNonce))
            assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(replacement.receive())))
        }
    }

    @Test
    fun delayedMismatchCannotClearAReplacementClaimByTheSameApprover() = runTest {
        val world = World(this)
        val listener = world.network.listen(JoinFixtures.browser)
        val original = request()
        val channel = world.network.dialer(JoinFixtures.host).dial(original.requester)
        val first = world.coordinator.enqueue(original, channel)
        val peer = listener.accept()
        world.coordinator.claim(first.requestId, claimant)
        assertTrue(JoinFrame.decode(checkNotNull(peer.receive())) is JoinFrame.Welcome)

        // Pause cancellation between queue removal and state cleanup, then reproduce the queue
        // side of a second enqueue and claim before that enqueue publishes its inbound state.
        assertTrue(world.queue.cancelClaim(first, claimant))
        nowMs += NearbyJoinQueue.REQUESTER_COOLDOWN_MS
        val next = original.copy(nonce = JoinFixtures.otherNonce.text)
        val replacement = world.queue.enqueue(next, next.requester)
        assertEquals(next, world.queue.claim(replacement, claimant))
        assertEquals(1, world.coordinator.retained)
        assertEquals(1, world.pending.waiting)

        // The original PendingJoins watcher still has the first channel and its terminal callback.
        peer.send(JoinFrame.encode(JoinFrame.Mismatch))
        runCurrent()

        assertEquals(null, peer.receive())
        assertEquals(0, world.pending.waiting)
        assertEquals(0, world.coordinator.retained)
        assertEquals(1, world.queue.waiting)
        assertEquals(next, world.queue.complete(replacement, claimant))
        assertFalse(world.pairing.isPaired(original.requester.hex))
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
