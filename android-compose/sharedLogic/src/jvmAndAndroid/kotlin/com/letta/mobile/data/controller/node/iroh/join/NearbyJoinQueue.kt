package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.pairing.join.JoinAccess
import com.letta.mobile.data.pairing.join.JoinFreshness
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinNonce
import com.letta.mobile.data.pairing.join.JoinPolicy
import com.letta.mobile.data.pairing.join.JoinRequest
import com.letta.mobile.data.transport.identity.TransportPeerId

@JvmInline
internal value class NearbyRequestId(val value: String)

/**
 * In-memory pre-approval queue for proposed requester-initiated nearby joins.
 *
 * This deliberately has no transport listener, pairing service, or persistence. Callers supply identities
 * proven by their transport handshakes; the queue verifies them against the request before accepting work.
 */
internal class NearbyJoinQueue(
    private val hostId: () -> JoinNodeId,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    internal data class Request(
        val requestId: NearbyRequestId,
        val requester: JoinNodeId,
        val selectedHost: JoinNodeId,
        val nonce: String,
        val createdAtSec: Long,
        val expiresAtSec: Long,
        val displayName: String,
        val requestedAccess: JoinAccess = JoinAccess.CHAT,
    ) {
        override fun toString(): String =
            "Request(requestId=$requestId, requester=$requester, selectedHost=$selectedHost, " +
                "nonce=<redacted>, createdAtSec=$createdAtSec, expiresAtSec=$expiresAtSec, " +
                "displayName=$displayName)"
    }

    internal data class Queued(val requestId: NearbyRequestId)
    internal data class Cancellation(val claimant: TransportPeerId?)

    internal enum class Result { BUSY, EXPIRED, REPLAYED, NOT_ALLOWED, CLAIMED }

    private data class Entry(
        val request: Request,
        val deadlineMs: Long,
        var claimant: TransportPeerId? = null,
    )

    private val lock = Any()
    private val entries = mutableMapOf<NearbyRequestId, Entry>()
    private val nonceExpiry = mutableMapOf<String, Long>()
    private val requesterExpiry = mutableMapOf<JoinNodeId, Long>()
    private val requesterCooldown = mutableMapOf<JoinNodeId, Long>()
    private val admissionBudget = ArrayDeque<Long>()

    fun enqueue(request: Request, authenticatedRequester: JoinNodeId): Queued {
        synchronized(lock) {
            reap()
            validate(request, authenticatedRequester)
            if (entries.containsKey(request.requestId)) fail(Result.REPLAYED)
            if (nonceExpiry.containsKey(request.nonce)) fail(Result.REPLAYED)
            if (requesterExpiry.containsKey(request.requester)) fail(Result.BUSY)
            if (requesterCooldown.containsKey(request.requester)) fail(Result.BUSY)
            if (entries.size >= MAX_UNSOLICITED_PENDING) fail(Result.BUSY)
            if (nonceExpiry.size >= MAX_REMEMBERED_NONCES) fail(Result.BUSY)
            if (admissionBudget.size >= MAX_ADMISSIONS_PER_WINDOW) fail(Result.BUSY)
            val deadlineMs = admissionDeadlineMs(request)
            entries[request.requestId] = Entry(request, deadlineMs)
            nonceExpiry[request.nonce] = replayDeadlineMs(request, deadlineMs)
            requesterExpiry[request.requester] = deadlineMs
            admissionBudget.addLast(nowMs())
            return Queued(request.requestId)
        }
    }

    fun requests(): List<Request> = synchronized(lock) {
        reap()
        entries.values.filter { it.claimant == null }.map { it.request }.sortedBy { it.createdAtSec }
    }

    fun claim(requestId: NearbyRequestId, authenticatedClaimant: TransportPeerId): Request {
        synchronized(lock) {
            reap()
            val entry = entries[requestId] ?: fail(Result.EXPIRED)
            if (entry.claimant != null) fail(Result.CLAIMED)
            if (entries.values.count { it.claimant == authenticatedClaimant } >= MAX_PER_APPROVER) {
                fail(Result.BUSY)
            }
            entry.claimant = authenticatedClaimant
            return entry.request
        }
    }

    private fun validate(request: Request, authenticatedRequester: JoinNodeId) {
        if (authenticatedRequester != request.requester || request.selectedHost != hostId()) fail(Result.NOT_ALLOWED)
        if (request.requestId.value.isBlank()) fail(Result.NOT_ALLOWED)
        val nonce = JoinNonce.parse(request.nonce) ?: fail(Result.NOT_ALLOWED)
        if (!fresh(request, nonce)) fail(Result.EXPIRED)
    }

    fun complete(requestId: NearbyRequestId, authenticatedClaimant: TransportPeerId): Request = synchronized(lock) {
        reap()
        val entry = entries[requestId] ?: fail(Result.EXPIRED)
        if (entry.claimant != authenticatedClaimant) fail(Result.NOT_ALLOWED)
        remove(entry)
        entry.request
    }

    fun cancelClaim(requestId: NearbyRequestId, authenticatedClaimant: TransportPeerId): Boolean = synchronized(lock) {
        reap()
        val entry = entries[requestId] ?: return@synchronized false
        if (entry.claimant != authenticatedClaimant) fail(Result.NOT_ALLOWED)
        remove(entry)
        true
    }

    fun cancel(requestId: NearbyRequestId, authenticatedRequester: JoinNodeId): Cancellation? = synchronized(lock) {
        reap()
        val entry = entries[requestId] ?: return@synchronized null
        if (entry.request.requester != authenticatedRequester) fail(Result.NOT_ALLOWED)
        remove(entry)
        Cancellation(entry.claimant)
    }

    fun contains(requestId: NearbyRequestId): Boolean = synchronized(lock) {
        reap()
        entries.containsKey(requestId)
    }

    internal val waiting: Int get() = synchronized(lock) {
        reap()
        entries.size
    }

    private fun fresh(request: Request, nonce: JoinNonce): Boolean {
        if (request.expiresAtSec < request.createdAtSec) return false
        if (request.expiresAtSec - request.createdAtSec > JoinPolicy.PENDING_TTL_SEC) return false
        val joinRequest = JoinRequest(request.requester, request.displayName, nonce, request.createdAtSec)
        return JoinPolicy.check(joinRequest, nowMs() / MS_PER_SEC) == JoinFreshness.FRESH &&
            request.expiresAtSec > nowMs() / MS_PER_SEC
    }

    private fun admissionDeadlineMs(request: Request): Long =
        minOf(request.expiresAtSec * MS_PER_SEC, nowMs() + JoinPolicy.PENDING_TTL_SEC * MS_PER_SEC)

    private fun replayDeadlineMs(request: Request, admissionDeadlineMs: Long): Long =
        maxOf(
            admissionDeadlineMs,
            (request.createdAtSec + JoinPolicy.QR_TTL_SEC + JoinPolicy.CLOCK_SKEW_SEC) * MS_PER_SEC,
        )

    private fun reap() {
        val now = nowMs()
        entries.values.filter { it.deadlineMs <= now }.forEach(::remove)
        nonceExpiry.entries.removeIf { it.value <= now }
        requesterExpiry.entries.removeIf { it.value <= now }
        requesterCooldown.entries.removeIf { it.value <= now }
        while (admissionBudget.firstOrNull()?.let { it <= now - ADMISSION_WINDOW_MS } == true) {
            admissionBudget.removeFirst()
        }
    }

    private fun remove(entry: Entry) {
        entries.remove(entry.request.requestId, entry)
        requesterExpiry.remove(entry.request.requester)
        requesterCooldown[entry.request.requester] = maxOf(
            requesterCooldown[entry.request.requester] ?: Long.MIN_VALUE,
            // Lazy cleanup must not restart a cooldown after the request expired.
            minOf(nowMs(), entry.deadlineMs) + REQUESTER_COOLDOWN_MS,
        )
    }

    private fun fail(result: Result): Nothing = throw NearbyJoinQueueException(result)

    internal class NearbyJoinQueueException(val result: Result) : IllegalStateException(result.name)

    internal companion object {
        /**
         * Unsolicited requester-initiated work leaves half of PendingJoins' eight slots available for
         * established QR admission. The queues are separate until a later approved integration.
         */
        const val MAX_UNSOLICITED_PENDING = PendingJoins.MAX_PENDING / 2
        const val MAX_PER_APPROVER = 2
        const val MAX_REMEMBERED_NONCES = 1_024
        const val MAX_ADMISSIONS_PER_WINDOW = 32
        const val REQUESTER_COOLDOWN_MS = 5_000L
        const val ADMISSION_WINDOW_MS = 60_000L
        private const val MS_PER_SEC = 1_000L
    }
}
