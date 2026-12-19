package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NearbyJoinQueueTest {
    private var nowMs = JoinFixtures.NOW_SEC * 1_000
    private val host = JoinFixtures.host
    private val requester = JoinFixtures.browser
    private val claimant = TransportPeerId("aa".repeat(32))

    private fun queue() = NearbyJoinQueue({ host }, { nowMs })

    private fun request(
        id: NearbyRequestId = NearbyRequestId("request-1"),
        requester: JoinNodeId = this.requester,
        selectedHost: JoinNodeId = host,
        nonce: String = JoinFixtures.nonce.text,
        created: Long = nowMs / 1_000,
        expires: Long = created + 90,
    ) = NearbyJoinQueue.Request(id, requester, selectedHost, nonce, created, expires, "Nearby Browser")

    @Test
    fun requiresTransportProvenRequesterAndSelectedHost() {
        val queue = queue()
        val other = checkNotNull(JoinNodeId.parse("44".repeat(32)))
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { queue.enqueue(request(), other) }
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) {
            queue.enqueue(request(selectedHost = other), requester)
        }
        assertEquals(0, queue.waiting)
    }

    @Test
    fun rejectsExpiredMalformedAndReplayedRequestsWithoutAllocatingASecondSlot() {
        val queue = queue()
        assertResult(NearbyJoinQueue.Result.EXPIRED) {
            queue.enqueue(request(expires = nowMs / 1_000), requester)
        }
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) {
            queue.enqueue(request(nonce = "not-a-canonical-nonce"), requester)
        }
        val now = nowMs / 1_000
        for (invalid in listOf(
            request(created = Long.MIN_VALUE, expires = now + 90),
            request(created = now, expires = Long.MAX_VALUE),
            request(created = Long.MAX_VALUE - 90, expires = Long.MAX_VALUE),
            request(created = now + 1, expires = now + 1),
        )) {
            assertResult(NearbyJoinQueue.Result.EXPIRED) { queue.enqueue(invalid, requester) }
        }
        assertEquals(0, queue.waiting)
        val admitted = queue.enqueue(request(), requester)
        assertEquals((now + 90) * 1_000, admitted.deadlineMs)
        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(id = NearbyRequestId("different-id")), requester)
        }
        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(nonce = JoinFixtures.otherNonce.text), requester)
        }
        assertEquals(1, queue.waiting)
    }

    @Test
    fun duplicateOpaqueRequestIdFromAnotherProvenRequesterCannotOverwriteOrDiscloseMetadata() {
        val queue = queue()
        val other = checkNotNull(JoinNodeId.parse("44".repeat(32)))
        val original = queue.enqueue(request(), requester)

        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(requester = other, nonce = JoinFixtures.otherNonce.text), other)
        }

        assertEquals(requester, queue.claim(original, claimant).requester)
        assertEquals(1, queue.waiting)
    }

    @Test
    fun permitsOnlyOneOutstandingRequestPerRequesterAndReleasesOnCancellationAndExpiry() {
        val queue = queue()
        val admission = queue.enqueue(request(), requester)
        assertResult(NearbyJoinQueue.Result.BUSY) {
            queue.enqueue(request(id = NearbyRequestId("request-2"), nonce = JoinFixtures.otherNonce.text), requester)
        }
        assertTrue(queue.cancel(admission, requester) != null)
        assertResult(NearbyJoinQueue.Result.BUSY) {
            queue.enqueue(request(id = NearbyRequestId("request-2"), nonce = JoinFixtures.otherNonce.text), requester)
        }
        nowMs += NearbyJoinQueue.REQUESTER_COOLDOWN_MS
        queue.enqueue(request(id = NearbyRequestId("request-2"), nonce = JoinFixtures.otherNonce.text), requester)
        nowMs += 91_000
        assertEquals(0, queue.waiting)
        assertResult(NearbyJoinQueue.Result.BUSY) {
            queue.enqueue(request(id = NearbyRequestId("request-3"), nonce = thirdNonce()), requester)
        }
        nowMs += NearbyJoinQueue.REQUESTER_COOLDOWN_MS - 1_000
        queue.enqueue(request(id = NearbyRequestId("request-3"), nonce = thirdNonce()), requester)
    }

    @Test
    fun admissionDeadlineDoesNotMoveWhenTheClockAdvances() {
        val queue = queue()
        val admission = queue.enqueue(request(expires = nowMs / 1_000 + JoinPolicy.PENDING_TTL_SEC), requester)
        nowMs += JoinPolicy.PENDING_TTL_SEC * 1_000
        assertEquals(0, queue.waiting)
        assertResult(NearbyJoinQueue.Result.EXPIRED) { queue.claim(admission, claimant) }
    }

    @Test
    fun nonceRemainsATombstoneAfterCancellationAndQueueExpiry() {
        val queue = queue()
        val original = request()
        val admission = queue.enqueue(original, requester)
        assertTrue(queue.cancel(admission, requester) != null)

        val other = checkNotNull(JoinNodeId.parse("44".repeat(32)))
        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(id = NearbyRequestId("request-2"), requester = other), other)
        }

        val expiringNonce = JoinFixtures.otherNonce.text
        queue.enqueue(request(id = NearbyRequestId("request-3"), requester = other, nonce = expiringNonce), other)
        nowMs += 91_000
        assertEquals(0, queue.waiting)
        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(id = NearbyRequestId("request-4"), requester = other, nonce = expiringNonce), other)
        }
    }

    @Test
    fun reusedRequestAndApproverCannotAuthorizeAnEarlierAdmission() {
        val queue = queue()
        val first = queue.enqueue(request(), requester)
        queue.claim(first, claimant)
        assertTrue(queue.cancelClaim(first, claimant))
        nowMs += NearbyJoinQueue.REQUESTER_COOLDOWN_MS

        val next = request(nonce = JoinFixtures.otherNonce.text, expires = JoinFixtures.NOW_SEC + 90)
        val replacement = queue.enqueue(next, requester)
        assertEquals(first.requestId, replacement.requestId)
        assertEquals(first.deadlineMs, replacement.deadlineMs)
        assertFalse(queue.contains(first))
        assertResult(NearbyJoinQueue.Result.EXPIRED) { queue.claim(first, claimant) }
        assertEquals(next, queue.claim(replacement, claimant))
        assertFalse(queue.cancelClaim(first, claimant))
        assertEquals(null, queue.cancel(first, requester))
        assertResult(NearbyJoinQueue.Result.EXPIRED) { queue.complete(first, claimant) }

        val other = TransportPeerId("bb".repeat(32))
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { queue.cancelClaim(replacement, other) }
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { queue.complete(replacement, other) }
        assertTrue(queue.contains(replacement))
        assertEquals(next, queue.complete(replacement, claimant))
        assertEquals(0, queue.waiting)
    }

    @Test
    fun globalAdmissionBudgetBoundsDistinctRequesterChurnAndRecoversAfterWindow() {
        val queue = queue()
        repeat(NearbyJoinQueue.MAX_ADMISSIONS_PER_WINDOW) { index ->
            val peer = checkNotNull(JoinNodeId.parse("%02x".format(0x20 + index).repeat(32)))
            val id = NearbyRequestId("budget-$index")
            val admission = queue.enqueue(request(id = id, requester = peer, nonce = nonceFor(index)), peer)
            assertTrue(queue.cancel(admission, peer) != null)
        }
        val saturated = checkNotNull(JoinNodeId.parse("70".repeat(32)))
        assertResult(NearbyJoinQueue.Result.BUSY) {
            queue.enqueue(request(id = NearbyRequestId("saturated"), requester = saturated, nonce = nonceFor(40)), saturated)
        }
        nowMs += NearbyJoinQueue.ADMISSION_WINDOW_MS
        queue.enqueue(request(id = NearbyRequestId("recovered"), requester = saturated, nonce = nonceFor(41)), saturated)
    }

    @Test
    fun unsolicitedRequestsReserveCapacityForExistingQrAdmission() {
        val queue = queue()
        repeat(NearbyJoinQueue.MAX_UNSOLICITED_PENDING) { index ->
            val other = checkNotNull(JoinNodeId.parse("%02x".format(0x40 + index).repeat(32)))
            queue.enqueue(
                request(
                    id = NearbyRequestId("request-$index"),
                    requester = other,
                    nonce = nonceFor(index),
                ),
                other,
            )
        }
        val next = checkNotNull(JoinNodeId.parse("55".repeat(32)))
        assertResult(NearbyJoinQueue.Result.BUSY) {
            queue.enqueue(request(id = NearbyRequestId("request-extra"), requester = next, nonce = thirdNonce()), next)
        }
        assertTrue(NearbyJoinQueue.MAX_UNSOLICITED_PENDING < PendingJoins.MAX_PENDING)
    }

    @Test
    fun onlyOneConcurrentClaimantWins() {
        val queue = queue()
        val admission = queue.enqueue(request(), requester)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        val results = ConcurrentLinkedQueue<Any>()
        try {
            repeat(2) { index ->
                pool.execute {
                    ready.countDown()
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) error("claim start timed out")
                        results += runCatching {
                            queue.claim(admission, TransportPeerId("%02x".format(index).repeat(32)))
                        }.fold(
                            onSuccess = { "won" },
                            onFailure = { (it as NearbyJoinQueue.NearbyJoinQueueException).result },
                        )
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "claimants did not become ready")
            start.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "claimants did not finish")
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "claim executor did not stop")
        }
        assertEquals(setOf("won", NearbyJoinQueue.Result.CLAIMED), results.toSet())
    }

    @Test
    fun requestStringDoesNotExposeTheNonce() {
        val value = request().toString()
        assertFalse(value.contains(JoinFixtures.nonce.text))
        assertTrue(value.contains("nonce=<redacted>"))
    }

    @Test
    fun cancelRequiresTheProvenRequesterAndDoesNotPersistOrPairAnything() {
        val queue = queue()
        val admission = queue.enqueue(request(), requester)
        val other = checkNotNull(JoinNodeId.parse("44".repeat(32)))
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { queue.cancel(admission, other) }
        assertTrue(queue.cancel(admission, requester) != null)
        assertEquals(null, queue.cancel(admission, requester))
        assertEquals(0, queue.waiting)
    }

    private fun nonceFor(seed: Int): String = checkNotNull(
        ca.oculair.baken.data.pairing.join.JoinNonce.of(JoinFixtures.counting(from = 80 + seed)),
    ).text

    private fun thirdNonce(): String = nonceFor(20)

    private fun assertResult(expected: NearbyJoinQueue.Result, block: () -> Unit) {
        val failure = assertFailsWith<NearbyJoinQueue.NearbyJoinQueueException>(block = block)
        assertEquals(expected, failure.result)
    }
}
