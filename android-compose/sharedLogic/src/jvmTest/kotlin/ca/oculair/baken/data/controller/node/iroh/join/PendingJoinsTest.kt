package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.errors.AdminRpcClientError
import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.pairing.join.InMemoryJoinNetwork
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinDialer
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.JoinRefusalCode
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.join.JoinRequestCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The host's rules for a browser sign-in: the welcome reaches only the browser in the QR, the grant never
 * exceeds the approver's, a nonce works once, only the approver may finish, and the browser or the clock can
 * end it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PendingJoinsTest {
    private val nowMs = JoinFixtures.NOW_SEC * 1_000
    private val admin = PendingJoins.Approver(TransportPeerId("aa".repeat(32)), setOf(IrohPeerCapabilities.ADMIN_FULL), null)
    private val chatApprover = PendingJoins.Approver(
        TransportPeerId("bb".repeat(32)),
        IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.DEVICES_APPROVE,
        setOf("agent-1"),
    )

    private class Host(scope: CoroutineScope, nowMs: Long) {
        val network = InMemoryJoinNetwork()
        val store = InMemoryPairedPeerStore()
        val pairing = IrohPairingService(store, nowMs = { nowMs })
        val joins = PendingJoins(network.dialer(JoinFixtures.host), pairing, { JoinFixtures.host }, scope, { nowMs })
    }

    private fun link(request: JoinRequest = JoinFixtures.request) = JoinRequestCodec.encode(request)

    private fun TestScope.host() = Host(backgroundScope, nowMs)

    private fun refusal(block: suspend () -> Unit): suspend () -> JoinRefusalCode? = {
        val error = runCatching { block() }.exceptionOrNull() as? AdminRpcClientError
        JoinRefusalCode.of(error?.message)
    }

    @Test
    fun admitWelcomesTheBrowserWithTheQrNonceAndAFreshHostNonce() = runTest {
        val host = host()
        val browser = host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        val welcome = JoinFrame.decode(checkNotNull(browser.accept().receive())) as JoinFrame.Welcome
        assertEquals(JoinFixtures.nonce.text, welcome.nonce)
        assertEquals(started.hostNonce.text, welcome.hostNonce)
        assertEquals(JoinFixtures.host, started.host)
        assertEquals(1, host.joins.waiting)
    }

    @Test
    fun confirmStoresTheBrowserGrantAndTellsTheBrowser() = runTest {
        val host = host()
        val browser = host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        val channel = browser.accept().also { it.receive() }
        val peer = host.joins.confirm(started.pendingId, admin.nodeId, JoinAccess.DESKTOP)
        assertEquals(JoinFixtures.browser.hex, peer.nodeId)
        assertEquals("Chrome on Windows", peer.name)
        assertEquals(IrohPeerCapabilities.DEFAULT_DESKTOP_ROLE, peer.capabilities)
        assertEquals(JoinFrame.Admitted("desktop"), JoinFrame.decode(checkNotNull(channel.receive())))
        assertTrue(host.pairing.isPaired(JoinFixtures.browser.hex))
        assertEquals(0, host.joins.waiting)
    }

    @Test
    fun theGrantNeverExceedsTheApproverAndCarriesItsAgentScope() = runTest {
        val host = host()
        host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), chatApprover)
        val peer = host.joins.confirm(started.pendingId, chatApprover.nodeId, JoinAccess.DESKTOP)
        assertEquals(IrohPeerCapabilities.CHAT_ROLE, peer.capabilities)
        assertEquals(setOf("agent-1"), peer.agentIds)
        assertFalse(IrohPeerCapabilities.ADMIN_FULL in peer.capabilities)
    }

    @Test
    fun anAdminApproverStillNeverMakesTheBrowserAnAdministrator() = runTest {
        val host = host()
        host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        val peer = host.joins.confirm(started.pendingId, admin.nodeId, JoinAccess.CHAT)
        assertEquals(IrohPeerCapabilities.CHAT_ROLE, peer.capabilities)
        assertNull(peer.agentIds)
    }

    @Test
    fun aQrNonceIsAcceptedOnce() = runTest {
        val host = host()
        host.network.listen(JoinFixtures.browser)
        host.joins.admit(link(), admin)
        assertEquals(JoinRefusalCode.REPLAYED, refusal { host.joins.admit(link(), admin) }())
    }

    @Test
    fun staleFutureAndDamagedCodesAreRefusedBeforeAnyDial() = runTest {
        val host = host()
        val expired = JoinFixtures.request.copy(createdAtSec = JoinFixtures.NOW_SEC - JoinPolicy.QR_TTL_SEC - JoinPolicy.CLOCK_SKEW_SEC - 1)
        val future = JoinFixtures.request.copy(createdAtSec = JoinFixtures.NOW_SEC + JoinPolicy.CLOCK_SKEW_SEC + 1)
        assertEquals(JoinRefusalCode.EXPIRED, refusal { host.joins.admit(link(expired), admin) }())
        assertEquals(JoinRefusalCode.CLOCK_WRONG, refusal { host.joins.admit(link(future), admin) }())
        assertEquals(JoinRefusalCode.NOT_A_JOIN_CODE, refusal { host.joins.admit("baken://pair?x", admin) }())
    }

    @Test
    fun aBrowserThatCannotBeReachedOrAnswersAsSomeoneElseIsNotWelcomed() = runTest {
        val host = host()
        assertEquals(JoinRefusalCode.UNREACHABLE, refusal { host.joins.admit(link(), admin) }())
        val impostor = checkNotNull(JoinNodeId.parse("44".repeat(32)))
        host.network.listen(JoinFixtures.browser)
        host.network.impostors[JoinFixtures.browser] = impostor
        val second = JoinFixtures.request.copy(nonce = JoinFixtures.otherNonce)
        assertEquals(JoinRefusalCode.UNREACHABLE, refusal { host.joins.admit(link(second), admin) }())
        assertEquals(0, host.joins.waiting)
    }

    @Test
    fun onlyTheApproverWhoStartedASignInMayFinishIt() = runTest {
        val host = host()
        host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        assertEquals(JoinRefusalCode.NOT_FOUND, refusal { host.joins.confirm(started.pendingId, chatApprover.nodeId, JoinAccess.CHAT) }())
        assertFalse(host.joins.cancel(started.pendingId, chatApprover.nodeId))
        assertFalse(host.pairing.isPaired(JoinFixtures.browser.hex))
        assertEquals(1, host.joins.waiting)
    }

    @Test
    fun cancelTellsTheBrowserNoAndStoresNothing() = runTest {
        val host = host()
        val browser = host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        val channel = browser.accept().also { it.receive() }
        assertTrue(host.joins.cancel(started.pendingId, admin.nodeId))
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
        assertFalse(host.pairing.isPaired(JoinFixtures.browser.hex))
        assertEquals(JoinRefusalCode.NOT_FOUND, refusal { host.joins.confirm(started.pendingId, admin.nodeId, JoinAccess.CHAT) }())
    }

    @Test
    fun aBrowserThatSaysTheCodesDifferEndsTheSignIn() = runTest {
        val host = host()
        val browser = host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        browser.accept().send(JoinFrame.encode(JoinFrame.Mismatch))
        runCurrent()
        assertEquals(0, host.joins.waiting)
        assertEquals(
            JoinRefusalCode.REFUSED_BY_BROWSER,
            refusal { host.joins.confirm(started.pendingId, admin.nodeId, JoinAccess.CHAT) }(),
        )
        assertFalse(host.pairing.isPaired(JoinFixtures.browser.hex))
    }

    @Test
    fun aSignInLeftWaitingExpiresAndTheBrowserIsTold() = runTest {
        val host = host()
        val browser = host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        val channel = browser.accept().also { it.receive() }
        advanceTimeBy(JoinPolicy.PENDING_TTL_SEC * 1_000 + 1)
        runCurrent()
        assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(channel.receive())))
        assertEquals(JoinRefusalCode.EXPIRED, refusal { host.joins.confirm(started.pendingId, admin.nodeId, JoinAccess.CHAT) }())
    }

    @Test
    fun confirmationHonorsTheClockBeforeTheWatcherRunsAndRemembersExpiryDuringRefusal() = runTest {
        val lifetime = JoinPolicy.PENDING_TTL_SEC * 1_000
        for (elapsed in listOf(lifetime - 1, lifetime, lifetime + 1)) {
            val host = host()
            val listener = host.network.listen(JoinFixtures.browser)
            var clock = nowMs
            val refusing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val dialer = JoinDialer { browser ->
                val channel = host.network.dialer(JoinFixtures.host).dial(browser)
                object : JoinChannel by channel {
                    override suspend fun send(frame: String) {
                        if (JoinFrame.decode(frame) == JoinFrame.Refused) {
                            refusing.complete(Unit)
                            release.await()
                        }
                        channel.send(frame)
                    }
                }
            }
            val joins = PendingJoins(dialer, host.pairing, { JoinFixtures.host }, backgroundScope, { clock })
            val id = joins.admit(link(), admin).pendingId
            val browser = listener.accept()
            assertTrue(JoinFrame.decode(checkNotNull(browser.receive())) is JoinFrame.Welcome)
            runCurrent()
            // Advance only the host clock. The timeout task is still asleep.
            clock += elapsed
            if (elapsed < lifetime) {
                joins.confirm(id, admin.nodeId, JoinAccess.CHAT)
                assertTrue(host.pairing.isPaired(JoinFixtures.browser.hex))
                // Admitted with exactly the role confirmed (chat) and no agent limit (the admin approver has none).
                assertEquals(JoinFrame.Admitted("chat"), JoinFrame.decode(checkNotNull(browser.receive())))
            } else {
                val confirm = refusal { joins.confirm(id, admin.nodeId, JoinAccess.CHAT) }
                val first = async(start = CoroutineStart.UNDISPATCHED) { confirm() }
                try {
                    assertTrue(refusing.isCompleted)
                    assertEquals(JoinRefusalCode.EXPIRED, confirm())
                } finally {
                    release.complete(Unit)
                }
                assertEquals(JoinRefusalCode.EXPIRED, first.await())
                assertEquals(JoinRefusalCode.EXPIRED, confirm())
                assertFalse(host.pairing.isPaired(JoinFixtures.browser.hex))
                assertEquals(JoinFrame.Refused, JoinFrame.decode(checkNotNull(browser.receive())))
            }
            assertNull(browser.receive())
            assertEquals(0, joins.waiting)
        }
    }

    @Test
    fun concurrentDialsReservePerApproverCapacityBeforeEitherCompletes() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blockedDialer = JoinDialer { browser ->
            entered.complete(Unit)
            release.await()
            object : JoinChannel {
                override val remote = browser
                override suspend fun send(frame: String) = Unit
                override suspend fun receive(): String? = null
                override suspend fun close() = Unit
            }
        }
        val pairing = IrohPairingService(InMemoryPairedPeerStore(), nowMs = { nowMs })
        val joins = PendingJoins(blockedDialer, pairing, { JoinFixtures.host }, backgroundScope, { nowMs })
        val first = async { joins.admit(link(fresh(checkNotNull(JoinNodeId.parse("50".repeat(32))), 1)), admin) }
        entered.await()
        val second = async { joins.admit(link(fresh(checkNotNull(JoinNodeId.parse("51".repeat(32))), 2)), admin) }
        runCurrent()
        val extra = fresh(checkNotNull(JoinNodeId.parse("52".repeat(32))), 3)
        assertEquals(JoinRefusalCode.BUSY, refusal { joins.admit(link(extra), admin) }())
        release.complete(Unit)
        first.await()
        second.await()
    }

    @Test
    fun aWelcomedInboundJoinConsumesOnlyOneSlotBeforeItsCallerReturns() = runTest {
        val host = host()
        val dialer = host.network.dialer(JoinFixtures.host)
        host.network.listen(JoinFixtures.browser)
        val inbound = dialer.dial(JoinFixtures.browser)
        val other = link(fresh(JoinFixtures.browser, 1))
        lateinit var joins: PendingJoins
        lateinit var second: Deferred<PendingJoins.Started>
        val hostId = {
            // The first entry is visible while its result is being assembled. Run the competing
            // admission through reserve immediately, before the inbound caller can return.
            if (joins.waiting == 1) {
                second = async(start = CoroutineStart.UNDISPATCHED) { joins.admit(other, admin) }
            }
            JoinFixtures.host
        }
        joins = PendingJoins(dialer, host.pairing, hostId, backgroundScope, { nowMs })

        val admission = PendingJoins.Inbound(inbound, nowMs + JoinPolicy.PENDING_TTL_SEC * 1_000)
        val first = joins.admitInbound(JoinFixtures.request, admin, admission)
        val otherStarted = second.await()
        assertEquals(PendingJoins.MAX_PER_APPROVER, joins.waiting)
        val extra = link(fresh(JoinFixtures.browser, 2))
        assertEquals(JoinRefusalCode.BUSY, refusal { joins.admit(extra, admin) }())
        assertTrue(joins.cancel(first.pendingId, admin.nodeId))
        assertTrue(joins.cancel(otherStarted.pendingId, admin.nodeId))
        assertEquals(0, joins.waiting)
    }

    @Test
    fun aStalledDialExpiresAndFreesBothReservedSlots() = runTest {
        val host = host()
        var attempts = 0
        val dialer = JoinDialer {
            attempts++
            if (attempts <= PendingJoins.MAX_PER_APPROVER) awaitCancellation()
            error("fresh dial reached")
        }
        val joins = PendingJoins(dialer, host.pairing, { JoinFixtures.host }, backgroundScope, { nowMs + testScheduler.currentTime })
        val stalled = List(PendingJoins.MAX_PER_APPROVER) { index ->
            async(start = CoroutineStart.UNDISPATCHED) {
                refusal { joins.admit(link(fresh(JoinFixtures.browser, index)), admin) }()
            }
        }
        val extra = link(fresh(JoinFixtures.browser, PendingJoins.MAX_PER_APPROVER))
        advanceTimeBy(JoinPolicy.PENDING_TTL_SEC * 1_000 - 1)
        assertEquals(JoinRefusalCode.BUSY, refusal { joins.admit(extra, admin) }())
        advanceTimeBy(1)
        runCurrent()
        stalled.forEach { assertEquals(JoinRefusalCode.EXPIRED, it.await()) }
        assertEquals(0, joins.waiting)
        assertEquals(JoinRefusalCode.UNREACHABLE, refusal { joins.admit(extra, admin) }())
        assertEquals(PendingJoins.MAX_PER_APPROVER + 1, attempts)
    }

    @Test
    fun aSlowDialDoesNotGiveWelcomeAnotherFullDeadline() = runTest {
        val host = host()
        val lifetime = JoinPolicy.PENDING_TTL_SEC * 1_000
        var closes = 0
        val dialer = JoinDialer { browser ->
            delay(lifetime - 1)
            object : JoinChannel {
                override val remote = browser
                override suspend fun send(frame: String): Unit = awaitCancellation()
                override suspend fun receive(): String? = error("no pending entry")
                override suspend fun close() { closes++ }
            }
        }
        val joins = PendingJoins(dialer, host.pairing, { JoinFixtures.host }, backgroundScope, { nowMs + testScheduler.currentTime })
        val result = async(start = CoroutineStart.UNDISPATCHED) { refusal { joins.admit(link(), admin) }() }
        advanceTimeBy(lifetime)
        runCurrent()
        assertTrue(result.isCompleted)
        assertEquals(JoinRefusalCode.EXPIRED, result.await())
        assertEquals(1, closes)
        assertEquals(0, joins.waiting)
    }

    @Test
    fun failedDialReleasesReservedCapacity() = runTest {
        val pairing = IrohPairingService(InMemoryPairedPeerStore(), nowMs = { nowMs })
        val joins = PendingJoins(JoinDialer { error("dial failed") }, pairing, { JoinFixtures.host }, backgroundScope, { nowMs })
        repeat(PendingJoins.MAX_PER_APPROVER + 1) { index ->
            val request = fresh(checkNotNull(JoinNodeId.parse("%02x".format(0x60 + index).repeat(32))), index)
            assertEquals(JoinRefusalCode.UNREACHABLE, refusal { joins.admit(link(request), admin) }())
        }
    }

    @Test
    fun pendingSignInsAreCappedPerApprover() = runTest {
        val host = host()
        repeat(PendingJoins.MAX_PER_APPROVER) { index ->
            val id = checkNotNull(JoinNodeId.parse("%02x".format(0x50 + index).repeat(32)))
            host.network.listen(id)
            host.joins.admit(link(fresh(id, index)), admin)
        }
        val extra = checkNotNull(JoinNodeId.parse("66".repeat(32)))
        host.network.listen(extra)
        assertEquals(JoinRefusalCode.BUSY, refusal { host.joins.admit(link(fresh(extra, 9)), admin) }())
    }

    @Test
    fun aBrowserAlreadySignedInKeepsItsExistingGrant() = runTest {
        val host = host()
        host.pairing.admit(JoinFixtures.browser, "Old", IrohPeerCapabilities.CHAT_ROLE, setOf("agent-9"))
        host.network.listen(JoinFixtures.browser)
        val started = host.joins.admit(link(), admin)
        val peer = host.joins.confirm(started.pendingId, admin.nodeId, JoinAccess.DESKTOP)
        assertEquals(IrohPeerCapabilities.CHAT_ROLE, peer.capabilities)
        assertEquals(setOf("agent-9"), peer.agentIds)

        // A nearby administrator with no explicit desktop grant must also keep that peer unchanged.
        val inbound = host.network.dialer(JoinFixtures.host).dial(JoinFixtures.browser)
        val next = JoinFixtures.request.copy(nonce = JoinFixtures.otherNonce)
        val admission = PendingJoins.Inbound(inbound, nowMs + JoinPolicy.PENDING_TTL_SEC * 1_000)
        val nearby = host.joins.admitInbound(next, admin, admission)
        assertEquals(peer, host.joins.confirm(nearby.pendingId, admin.nodeId, JoinAccess.DESKTOP))
    }

    @Test
    fun theStoredGrantRefusesAdministrator() {
        val pairing = IrohPairingService(InMemoryPairedPeerStore())
        assertFailsWith<IllegalArgumentException> {
            pairing.admit(checkNotNull(JoinNodeId.parse("cc".repeat(32))), "x", setOf(IrohPeerCapabilities.ADMIN_FULL), null)
        }
    }

    private fun fresh(browser: JoinNodeId, seed: Int) =
        JoinRequest(browser, "Browser $seed", checkNotNull(JoinNonce.of(JoinFixtures.counting(from = 40 + seed))), JoinFixtures.NOW_SEC)
}
