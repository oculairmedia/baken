package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.pairing.join.JoinFixtures
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinPolicy
import com.letta.mobile.data.transport.identity.TransportPeerId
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
        id: String = "request-1",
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
        queue.enqueue(request(), requester)
        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(id = "different-id"), requester)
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
        queue.enqueue(request(), requester)

        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(requester = other, nonce = JoinFixtures.otherNonce.text), other)
        }

        assertEquals(requester, queue.claim("request-1", claimant).requester)
        assertEquals(1, queue.waiting)
    }

    @Test
    fun permitsOnlyOneOutstandingRequestPerRequesterAndReleasesOnCancellationAndExpiry() {
        val queue = queue()
        queue.enqueue(request(), requester)
        assertResult(NearbyJoinQueue.Result.BUSY) {
            queue.enqueue(request(id = "request-2", nonce = JoinFixtures.otherNonce.text), requester)
        }
        assertTrue(queue.cancel("request-1", requester))
        queue.enqueue(request(id = "request-2", nonce = JoinFixtures.otherNonce.text), requester)
        nowMs += 91_000
        assertEquals(0, queue.waiting)
        queue.enqueue(request(id = "request-3", nonce = thirdNonce()), requester)
    }

    @Test
    fun admissionDeadlineDoesNotMoveWhenTheClockAdvances() {
        val queue = queue()
        queue.enqueue(request(expires = nowMs / 1_000 + JoinPolicy.PENDING_TTL_SEC), requester)
        nowMs += JoinPolicy.PENDING_TTL_SEC * 1_000
        assertEquals(0, queue.waiting)
        assertResult(NearbyJoinQueue.Result.EXPIRED) { queue.claim("request-1", claimant) }
    }

    @Test
    fun nonceRemainsATombstoneAfterCancellationAndQueueExpiry() {
        val queue = queue()
        val original = request()
        queue.enqueue(original, requester)
        assertTrue(queue.cancel(original.requestId, requester))

        val other = checkNotNull(JoinNodeId.parse("44".repeat(32)))
        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(id = "request-2", requester = other), other)
        }

        val expiringNonce = JoinFixtures.otherNonce.text
        queue.enqueue(request(id = "request-3", requester = other, nonce = expiringNonce), other)
        nowMs += 91_000
        assertEquals(0, queue.waiting)
        assertResult(NearbyJoinQueue.Result.REPLAYED) {
            queue.enqueue(request(id = "request-4", requester = other, nonce = expiringNonce), other)
        }
    }

    @Test
    fun unsolicitedRequestsReserveCapacityForExistingQrAdmission() {
        val queue = queue()
        repeat(NearbyJoinQueue.MAX_UNSOLICITED_PENDING) { index ->
            val other = checkNotNull(JoinNodeId.parse("%02x".format(0x40 + index).repeat(32)))
            queue.enqueue(
                request(
                    id = "request-$index",
                    requester = other,
                    nonce = nonceFor(index),
                ),
                other,
            )
        }
        val next = checkNotNull(JoinNodeId.parse("55".repeat(32)))
        assertResult(NearbyJoinQueue.Result.BUSY) {
            queue.enqueue(request(id = "request-extra", requester = next, nonce = thirdNonce()), next)
        }
        assertTrue(NearbyJoinQueue.MAX_UNSOLICITED_PENDING < PendingJoins.MAX_PENDING)
    }

    @Test
    fun onlyOneConcurrentClaimantWins() {
        val queue = queue()
        queue.enqueue(request(), requester)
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
                            queue.claim("request-1", TransportPeerId("%02x".format(index).repeat(32)))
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
        queue.enqueue(request(), requester)
        val other = checkNotNull(JoinNodeId.parse("44".repeat(32)))
        assertResult(NearbyJoinQueue.Result.NOT_ALLOWED) { queue.cancel("request-1", other) }
        assertTrue(queue.cancel("request-1", requester))
        assertFalse(queue.cancel("request-1", requester))
        assertEquals(0, queue.waiting)
    }

    private fun nonceFor(seed: Int): String = checkNotNull(
        com.letta.mobile.data.pairing.join.JoinNonce.of(JoinFixtures.counting(from = 80 + seed)),
    ).text

    private fun thirdNonce(): String = nonceFor(20)

    private fun assertResult(expected: NearbyJoinQueue.Result, block: () -> Unit) {
        val failure = assertFailsWith<NearbyJoinQueue.NearbyJoinQueueException>(block = block)
        assertEquals(expected, failure.result)
    }
}
