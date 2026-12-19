package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinDialer
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinFreshness
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.JoinRandom
import ca.oculair.baken.data.pairing.join.JoinRefusalCode
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.join.JoinRequestCodec
import ca.oculair.baken.data.pairing.join.ParsedJoin
import ca.oculair.baken.data.pairing.join.PendingJoinId
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * The host's browser sign-ins that a paired device has started and not yet finished.
 *
 * [admit] reads a browser's join QR, dials the browser ([JoinDialer]) and welcomes it with a fresh host
 * nonce; [confirm] stores the browser's grant and tells it so; [cancel] tells it no. A pending sign-in
 * lives only in memory, for at most [JoinPolicy.PENDING_TTL_SEC], belongs to the device that started it
 * (only that device may confirm or cancel it) and ends when the browser hangs up or says the codes
 * differ. Each QR nonce is accepted once.
 *
 * The grant never exceeds the approver's own, is never admin.full, and carries the approver's agent scope.
 */
class PendingJoins(
    private val dialer: JoinDialer,
    private val pairing: IrohPairingService,
    private val hostId: () -> JoinNodeId,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    /** The paired device asking: its proven NodeId, its grant and its agent scope (null = every agent). */
    data class Approver(val nodeId: TransportPeerId, val capabilities: Set<String>, val agentIds: Set<String>?)

    /** What [admit] answers: the approver shows the comparison code from these values. */
    data class Started(val pendingId: PendingJoinId, val host: JoinNodeId, val hostNonce: HostNonce, val request: JoinRequest)

    private class Pending(
        val id: PendingJoinId,
        val request: JoinRequest,
        val approver: Approver,
        val channel: JoinChannel,
        val deadlineMs: Long,
    ) {
        var watcher: Job? = null

        suspend fun finish(frame: JoinFrame) {
            watcher?.cancel()
            channel.sendTerminal(frame)
        }

        fun event(name: String) {
            Telemetry.event(
                "IrohJoin", name,
                "browser" attr request.browser.hex,
                "approver" attr approver.nodeId.value,
            )
        }
    }

    /** Why a sign-in ended without the approver, kept briefly so the approver hears why rather than "not found". */
    private class Ended(val reason: JoinRefusalCode, val forgetAtMs: Long)

    private val pending = ConcurrentHashMap<PendingJoinId, Pending>()
    private val usedNonces = ConcurrentHashMap<String, Long>()
    private val endedWith = ConcurrentHashMap<PendingJoinId, Ended>()
    private val reservationLock = Any()
    private var reserved = 0
    private val reservedByApprover = mutableMapOf<TransportPeerId, Int>()

    val waiting: Int get() = pending.size

    suspend fun admit(link: String, approver: Approver): Started {
        val request = freshRequest(link, nowMs() / MS_PER_SEC)
        return request.start(approver)
    }

    /** The original inbound channel and its absolute admission deadline travel together. */
    internal class Inbound(val channel: JoinChannel, val deadlineMs: Long)

    internal suspend fun admitInbound(
        request: JoinRequest,
        approver: Approver,
        inbound: Inbound,
        onTerminal: suspend () -> Unit = {},
    ): Started {
        val channel = inbound.channel
        if (channel.remote != request.browser) {
            channel.close()
            refuse(JoinRefusalCode.UNREACHABLE)
        }
        // Nearby approval requires an explicit intersection even for an administrator.
        // Keep the full reviewed identity in the coordinator for authorization rechecks.
        val limited = approver.copy(capabilities = approver.capabilities - IrohPeerCapabilities.ADMIN_FULL)
        return request.start(limited, inbound.deadlineMs, onTerminal, channel)
    }

    private suspend fun JoinRequest.start(
        approver: Approver,
        deadlineMs: Long = Long.MAX_VALUE,
        onTerminal: suspend () -> Unit = {},
        inbound: JoinChannel? = null,
    ): Started {
        val deadline = minOf(deadlineMs, reserve(this, approver))
        var opened = inbound
        var welcomed: Pending? = null
        val hostNonce: HostNonce
        try {
            // Capture inside the timeout so a channel returned concurrently with cancellation
            // is still closed. Sending Welcome consumes only the remaining admission time.
            val channel = inbound ?: withTimeoutOrNull(deadline - nowMs()) {
                dial(this@start).also { opened = it }
            } ?: refuse(JoinRefusalCode.EXPIRED)
            hostNonce = checkNotNull(HostNonce.of(randomBytes()))
            val id = PendingJoinId(checkNotNull(JoinRandom.encode(randomBytes())))
            val frame = JoinFrame.encode(JoinFrame.Welcome(nonce.text, hostNonce.text))
            sendWelcome(channel, deadline, frame)
            welcomed = Pending(id, this, approver, channel, deadline)
        } finally {
            finishReservation(approver, welcomed)
            if (welcomed == null) withContext(NonCancellable) { opened?.close() }
        }
        val entry = checkNotNull(welcomed)
        entry.watcher = scope.launch { watch(entry, onTerminal) }
        entry.event("join.welcomed")
        return Started(entry.id, hostId(), hostNonce, this)
    }

    private suspend fun sendWelcome(channel: JoinChannel, deadlineMs: Long, welcome: String) {
        runCatching {
            withTimeoutOrNull(deadlineMs - nowMs()) { channel.send(welcome) }
        }.getOrElse { failure ->
            if (failure is CancellationException || failure !is Exception) throw failure
            refuse(JoinRefusalCode.UNREACHABLE)
        } ?: refuse(JoinRefusalCode.EXPIRED)
    }

    /**
     * Admits the pending device with [access], limited to [agentIds] when the approver picked agents (null keeps the
     * approver's own scope). Both are capped at what the approver holds itself.
     */
    suspend fun confirm(
        pendingId: PendingJoinId,
        approverId: TransportPeerId,
        access: JoinAccess,
        agentIds: Set<String>? = null,
    ): PairedPeer {
        val entry = take(pendingId, approverId)
        val peer = runCatching {
            val existing = pairing.peer(entry.request.browser.hex)
            when {
                existing == null -> pairing.admit(
                    nodeId = entry.request.browser,
                    name = entry.request.displayName,
                    capabilities = grantFor(access, entry.approver),
                    agentIds = JoinScope.of(agentIds, entry.approver),
                )
                // Already paired: picked agents only ever narrow what it holds, never widen it.
                agentIds != null -> JoinScope.narrow(pairing, existing, JoinScope.of(agentIds, entry.approver))
                else -> existing
            }
        }.getOrElse { failure ->
            runCatching { entry.finish(JoinFrame.Refused) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        // Tell the device what it holds, so it can say so: the role (when its grant is exactly one) and its agents.
        entry.finish(JoinFrame.Admitted(JoinScope.roleOf(pairing, peer.capabilities)?.wire, peer.agentIds?.sorted()))
        entry.event("join.admitted")
        return peer
    }

    suspend fun cancel(pendingId: PendingJoinId, approverId: TransportPeerId): Boolean {
        val entry = pending[pendingId]?.takeIf { it.approver.nodeId == approverId } ?: return false
        if (!pending.remove(pendingId, entry)) return false
        entry.finish(JoinFrame.Refused)
        entry.event("join.cancelled")
        return true
    }

    /** The grant for [access]: the host's role of that name, cut down to what [approver] holds itself. */
    private fun grantFor(access: JoinAccess, approver: Approver): Set<String> {
        val role = pairing.roles().getValue(access.wire) - IrohPeerCapabilities.ADMIN_FULL
        val granted = if (IrohPeerCapabilities.ADMIN_FULL in approver.capabilities) role else role intersect approver.capabilities
        if (granted.isEmpty()) refuse(JoinRefusalCode.NOT_ALLOWED)
        return granted
    }

    /** Atomically takes the QR nonce and global/approver capacity before any dial or welcome can suspend. */
    private fun reserve(request: JoinRequest, approver: Approver): Long = synchronized(reservationLock) {
        val now = nowMs()
        usedNonces.entries.removeIf { it.value <= now }
        val approverCount = pending.values.count { it.approver.nodeId == approver.nodeId } +
            (reservedByApprover[approver.nodeId] ?: 0)
        if (pending.size + reserved >= MAX_PENDING || approverCount >= MAX_PER_APPROVER) refuse(JoinRefusalCode.BUSY)
        if (usedNonces.size >= MAX_REMEMBERED_NONCES) refuse(JoinRefusalCode.BUSY)
        val forgetAt = now + (JoinPolicy.QR_TTL_SEC + 2 * JoinPolicy.CLOCK_SKEW_SEC) * MS_PER_SEC
        if (usedNonces.putIfAbsent(request.nonce.text, forgetAt) != null) refuse(JoinRefusalCode.REPLAYED)
        reserved += 1
        reservedByApprover[approver.nodeId] = (reservedByApprover[approver.nodeId] ?: 0) + 1
        now + JoinPolicy.PENDING_TTL_SEC * MS_PER_SEC
    }

    /** A successful welcome transfers its slot to pending. Failure or cancellation simply frees it. */
    private fun finishReservation(approver: Approver, welcomed: Pending?) = synchronized(reservationLock) {
        check(reserved > 0) { "join reservation released twice" }
        reserved -= 1
        val remaining = checkNotNull(reservedByApprover[approver.nodeId]) - 1
        if (remaining == 0) reservedByApprover.remove(approver.nodeId) else reservedByApprover[approver.nodeId] = remaining
        if (welcomed != null) pending[welcomed.id] = welcomed
    }

    private suspend fun dial(request: JoinRequest): JoinChannel {
        val channel = runCatching { dialer.dial(request.browser) }.getOrElse { error ->
            if (error is CancellationException) throw error
            if (error !is Exception) throw error
            dialFailed(request, error)
        }
        // The QUIC handshake proved who answered: only the browser named in the QR may be welcomed.
        if (channel.remote != request.browser) {
            withContext(NonCancellable) { channel.close() }
            refuse(JoinRefusalCode.UNREACHABLE)
        }
        return channel
    }

    /** Ends [entry] when the browser hangs up or reports a mismatch, or when its time is up. */
    private suspend fun watch(entry: Pending, onTerminal: suspend () -> Unit) {
        val ended = withTimeoutOrNull((entry.deadlineMs - nowMs()).coerceAtLeast(0L)) {
            while (true) {
                val frame = entry.channel.receive()
                if (frame == null || JoinFrame.decode(frame) == JoinFrame.Mismatch) break
            }
        }
        val reason = if (ended == null) JoinRefusalCode.EXPIRED else JoinRefusalCode.REFUSED_BY_BROWSER
        synchronized(reservationLock) {
            if (!pending.remove(entry.id, entry)) return
            endedWith[entry.id] = Ended(reason, nowMs() + REFUSAL_MEMORY_MS)
        }
        entry.event(if (ended == null) "join.expired" else "join.refused_by_browser")
        try {
            if (ended == null) entry.channel.sendTerminal(JoinFrame.Refused) else entry.channel.close()
        } finally {
            onTerminal()
        }
    }

    private suspend fun take(pendingId: PendingJoinId, approverId: TransportPeerId): Pending {
        // A delayed watcher cannot extend a sign-in. Publish the refusal atomically with
        // removal so a retry sees EXPIRED even while the first refusal is still being sent.
        val expired = synchronized(reservationLock) {
            val now = nowMs()
            endedWith.entries.removeIf { it.value.forgetAtMs <= now }
            val entry = pending[pendingId]?.takeIf { it.approver.nodeId == approverId }
            if (entry == null || !pending.remove(pendingId, entry)) {
                refuse(endedWith[pendingId]?.reason ?: JoinRefusalCode.NOT_FOUND)
            }
            if (now < entry.deadlineMs) return entry
            endedWith[pendingId] = Ended(JoinRefusalCode.EXPIRED, now + REFUSAL_MEMORY_MS)
            entry
        }
        expired.event("join.expired")
        expired.finish(JoinFrame.Refused)
        refuse(JoinRefusalCode.EXPIRED)
    }

    private fun randomBytes(): ByteArray = ByteArray(JoinRandom.BYTES).also(random::nextBytes)

    companion object {
        const val MAX_PENDING = 8
        const val MAX_PER_APPROVER = 2
        const val MAX_REMEMBERED_NONCES = 1_024
        private const val MS_PER_SEC = 1_000L
        private const val REFUSAL_MEMORY_MS = 60_000L
    }
}

private const val TERMINAL_SEND_MS = 2_000L

private fun freshRequest(link: String, nowSec: Long): JoinRequest {
    val parsed = JoinRequestCodec.parse(link) as? ParsedJoin.Valid ?: refuse(JoinRefusalCode.NOT_A_JOIN_CODE)
    return when (JoinPolicy.check(parsed.request, nowSec)) {
        JoinFreshness.FRESH -> parsed.request
        JoinFreshness.EXPIRED -> refuse(JoinRefusalCode.EXPIRED)
        JoinFreshness.FROM_THE_FUTURE -> refuse(JoinRefusalCode.CLOCK_WRONG)
    }
}

internal suspend fun JoinChannel.sendTerminal(frame: JoinFrame) = withContext(NonCancellable) {
    try {
        withTimeoutOrNull(TERMINAL_SEND_MS) { runCatching { send(JoinFrame.encode(frame)) } }
    } finally {
        close()
    }
    Unit
}

private fun refuse(code: JoinRefusalCode): Nothing = adminError(code.message)

private fun dialFailed(request: JoinRequest, e: Exception): Nothing {
    Telemetry.event(
        "IrohJoin", "join.dial_failed", "browser" attr request.browser.hex,
        "error" attr (e::class.simpleName ?: "error"),
    )
    refuse(JoinRefusalCode.UNREACHABLE)
}

/** The agents a joining device may use: what its approver picked, never more than the approver holds. */
internal object JoinScope {
    /** The join role [capabilities] is, as the host defines it; null when it is neither (or a mix). */
    fun roleOf(pairing: IrohPairingService, capabilities: Set<String>): JoinAccess? =
        JoinAccess.entries.firstOrNull { pairing.roles()[it.wire]?.minus(IrohPeerCapabilities.ADMIN_FULL) == capabilities }

    /** [peer] limited to the agents in [picked] it could already use; a request that leaves it none is refused. */
    fun narrow(pairing: IrohPairingService, peer: PairedPeer, picked: Set<String>?): PairedPeer {
        val scope = picked ?: return peer
        val kept = peer.agentIds?.let(scope::intersect) ?: scope
        if (kept.isEmpty()) refuse(JoinRefusalCode.NOT_ALLOWED)
        if (kept == peer.agentIds) return peer
        return pairing.setAgentScope(peer.nodeId, kept) ?: refuse(JoinRefusalCode.NOT_ALLOWED)
    }

    /** The agents the new device may use: the picked ones inside the approver's own scope, or that scope. */
    fun of(picked: Set<String>?, approver: PendingJoins.Approver): Set<String>? {
        if (picked == null) return approver.agentIds
        val scope = approver.agentIds?.let(picked::intersect) ?: picked
        if (scope.isEmpty()) refuse(JoinRefusalCode.NOT_ALLOWED)
        return scope
    }
}
