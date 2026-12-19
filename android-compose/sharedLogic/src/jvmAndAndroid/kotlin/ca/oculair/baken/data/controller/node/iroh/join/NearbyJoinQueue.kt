package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinFreshness
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.transport.identity.TransportPeerId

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

    /** Identity is specific to this admission. A requester may reuse the opaque ID with a fresh nonce. */
    internal class Queued(val requestId: NearbyRequestId, val deadlineMs: Long)
    internal data class Cancellation(val claimant: TransportPeerId?)

    internal enum class Result { BUSY, EXPIRED, REPLAYED, NOT_ALLOWED, CLAIMED }

    private class Entry(val request: Request, val deadlineMs: Long) {
        val admission = Queued(request.requestId, deadlineMs)
        var claimant: TransportPeerId? = null
    }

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
            val entry = Entry(request, deadlineMs)
            entries[request.requestId] = entry
            nonceExpiry[request.nonce] = replayDeadlineMs(request, deadlineMs)
            requesterExpiry[request.requester] = deadlineMs
            admissionBudget.addLast(nowMs())
            return entry.admission
        }
    }

    fun requests(): List<Request> = synchronized(lock) {
        reap()
        entries.values.filter { it.claimant == null }.map { it.request }.sortedBy { it.createdAtSec }
    }

    fun claim(admission: Queued, authenticatedClaimant: TransportPeerId): Request {
        synchronized(lock) {
            val entry = current(admission) ?: fail(Result.EXPIRED)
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

    fun complete(admission: Queued, authenticatedClaimant: TransportPeerId): Request = synchronized(lock) {
        val entry = current(admission) ?: fail(Result.EXPIRED)
        if (entry.claimant != authenticatedClaimant) fail(Result.NOT_ALLOWED)
        remove(entry)
        entry.request
    }

    fun cancelClaim(admission: Queued, authenticatedClaimant: TransportPeerId): Boolean = synchronized(lock) {
        val entry = current(admission) ?: return@synchronized false
        if (entry.claimant != authenticatedClaimant) fail(Result.NOT_ALLOWED)
        remove(entry)
        true
    }

    fun cancel(admission: Queued, authenticatedRequester: JoinNodeId): Cancellation? = synchronized(lock) {
        val entry = current(admission) ?: return@synchronized null
        if (entry.request.requester != authenticatedRequester) fail(Result.NOT_ALLOWED)
        remove(entry)
        Cancellation(entry.claimant)
    }

    fun contains(admission: Queued): Boolean = synchronized(lock) { current(admission) != null }

    /** Caller holds the queue lock across this identity check and the mutation it authorizes. */
    private fun current(admission: Queued): Entry? {
        reap()
        return entries[admission.requestId]?.takeIf { it.admission === admission }
    }

    internal val waiting: Int get() = synchronized(lock) {
        reap()
        entries.size
    }

    private fun fresh(request: Request, nonce: JoinNonce): Boolean {
        // Both the admission deadline and the longer nonce retention deadline must fit in milliseconds.
        if (request.createdAtSec !in 0L..MAX_CREATION_SEC) return false
        if (request.expiresAtSec !in (request.createdAtSec + 1)..MAX_SECONDS) return false
        if (request.expiresAtSec - request.createdAtSec > JoinPolicy.PENDING_TTL_SEC) return false
        val nowSec = nowMs() / MS_PER_SEC
        val joinRequest = JoinRequest(request.requester, request.displayName, nonce, request.createdAtSec)
        return JoinPolicy.check(joinRequest, nowSec) == JoinFreshness.FRESH && request.expiresAtSec > nowSec
    }

    private fun admissionDeadlineMs(request: Request): Long =
        minOf(request.expiresAtSec * MS_PER_SEC, nowMs() + JoinPolicy.PENDING_TTL_SEC * MS_PER_SEC)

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
        private const val MAX_SECONDS = Long.MAX_VALUE / MS_PER_SEC
        private const val MAX_CREATION_SEC = MAX_SECONDS - JoinPolicy.QR_TTL_SEC - JoinPolicy.CLOCK_SKEW_SEC

        private fun replayDeadlineMs(request: Request, admissionDeadlineMs: Long): Long =
            maxOf(
                admissionDeadlineMs,
                (request.createdAtSec + JoinPolicy.QR_TTL_SEC + JoinPolicy.CLOCK_SKEW_SEC) * MS_PER_SEC,
            )
    }
}
