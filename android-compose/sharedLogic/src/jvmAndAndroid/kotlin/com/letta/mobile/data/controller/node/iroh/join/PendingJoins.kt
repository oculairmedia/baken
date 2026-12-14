package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.PairedPeer
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.pairing.join.HostNonce
import com.letta.mobile.data.pairing.join.JoinAccess
import com.letta.mobile.data.pairing.join.JoinChannel
import com.letta.mobile.data.pairing.join.JoinDialer
import com.letta.mobile.data.pairing.join.JoinFrame
import com.letta.mobile.data.pairing.join.JoinFreshness
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinPolicy
import com.letta.mobile.data.pairing.join.JoinRandom
import com.letta.mobile.data.pairing.join.JoinRefusalCode
import com.letta.mobile.data.pairing.join.JoinRequest
import com.letta.mobile.data.pairing.join.JoinRequestCodec
import com.letta.mobile.data.pairing.join.ParsedJoin
import com.letta.mobile.data.pairing.join.PendingJoinId
import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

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
    ) {
        var watcher: Job? = null
    }

    /** Why a sign-in ended without the approver, kept briefly so the approver hears why rather than "not found". */
    private class Ended(val reason: JoinRefusalCode, val forgetAtMs: Long)

    private val pending = ConcurrentHashMap<PendingJoinId, Pending>()
    private val usedNonces = ConcurrentHashMap<String, Long>()
    private val endedWith = ConcurrentHashMap<PendingJoinId, Ended>()

    val waiting: Int get() = pending.size

    suspend fun admit(link: String, approver: Approver): Started {
        val request = freshRequest(link)
        reserve(request, approver)
        return start(request, approver, dial(request))
    }

    internal suspend fun admitInbound(
        request: JoinRequest,
        approver: Approver,
        channel: JoinChannel,
        onTerminal: suspend () -> Unit = {},
    ): Started {
        if (channel.remote != request.browser) {
            channel.close()
            refuse(JoinRefusalCode.UNREACHABLE)
        }
        reserve(request, approver)
        return start(request, approver, channel, onTerminal)
    }

    private suspend fun start(
        request: JoinRequest,
        approver: Approver,
        channel: JoinChannel,
        onTerminal: suspend () -> Unit = {},
    ): Started {
        val hostNonce = checkNotNull(HostNonce.of(randomBytes()))
        val id = PendingJoinId(checkNotNull(JoinRandom.encode(randomBytes())))
        val entry = Pending(id, request, approver, channel)
        val welcomed = runCatching { channel.send(JoinFrame.encode(JoinFrame.Welcome(request.nonce.text, hostNonce.text))) }
        if (welcomed.isFailure) {
            channel.close()
            refuse(JoinRefusalCode.UNREACHABLE)
        }
        pending[entry.id] = entry
        entry.watcher = scope.launch { watch(entry, onTerminal) }
        event("join.welcomed", entry)
        return Started(entry.id, hostId(), hostNonce, request)
    }

    suspend fun confirm(pendingId: PendingJoinId, approverId: TransportPeerId, access: JoinAccess): PairedPeer {
        val entry = take(pendingId, approverId)
        val peer = runCatching {
            pairing.peer(entry.request.browser.hex) ?: pairing.admit(
                nodeId = entry.request.browser,
                name = entry.request.displayName,
                capabilities = grantFor(access, entry.approver),
                agentIds = entry.approver.agentIds,
            )
        }.getOrElse { failure ->
            runCatching { finish(entry, JoinFrame.Refused) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        finish(entry, JoinFrame.Admitted)
        event("join.admitted", entry)
        return peer
    }

    suspend fun cancel(pendingId: PendingJoinId, approverId: TransportPeerId): Boolean {
        val entry = pending[pendingId]?.takeIf { it.approver.nodeId == approverId } ?: return false
        if (!pending.remove(pendingId, entry)) return false
        finish(entry, JoinFrame.Refused)
        event("join.cancelled", entry)
        return true
    }

    /** The grant for [access]: the host's role of that name, cut down to what [approver] holds itself. */
    private fun grantFor(access: JoinAccess, approver: Approver): Set<String> {
        val role = pairing.roles().getValue(access.wire) - IrohPeerCapabilities.ADMIN_FULL
        val granted = if (IrohPeerCapabilities.ADMIN_FULL in approver.capabilities) role else role intersect approver.capabilities
        if (granted.isEmpty()) refuse(JoinRefusalCode.NOT_ALLOWED)
        return granted
    }

    private fun freshRequest(link: String): JoinRequest {
        val parsed = JoinRequestCodec.parse(link) as? ParsedJoin.Valid ?: refuse(JoinRefusalCode.NOT_A_JOIN_CODE)
        when (JoinPolicy.check(parsed.request, nowMs() / MS_PER_SEC)) {
            JoinFreshness.FRESH -> Unit
            JoinFreshness.EXPIRED -> refuse(JoinRefusalCode.EXPIRED)
            JoinFreshness.FROM_THE_FUTURE -> refuse(JoinRefusalCode.CLOCK_WRONG)
        }
        return parsed.request
    }

    /** Takes the QR's nonce (once only) and a pending slot, or refuses. */
    private fun reserve(request: JoinRequest, approver: Approver) {
        val now = nowMs()
        usedNonces.entries.removeIf { it.value <= now }
        if (pending.size >= MAX_PENDING || pending.values.count { it.approver.nodeId == approver.nodeId } >= MAX_PER_APPROVER) {
            refuse(JoinRefusalCode.BUSY)
        }
        if (usedNonces.size >= MAX_REMEMBERED_NONCES) refuse(JoinRefusalCode.BUSY)
        val forgetAt = now + (JoinPolicy.QR_TTL_SEC + 2 * JoinPolicy.CLOCK_SKEW_SEC) * MS_PER_SEC
        if (usedNonces.putIfAbsent(request.nonce.text, forgetAt) != null) refuse(JoinRefusalCode.REPLAYED)
    }

    private suspend fun dial(request: JoinRequest): JoinChannel {
        val channel = runCatching { dialer.dial(request.browser) }.getOrElse { error ->
            if (error is CancellationException) throw error
            if (error !is Exception) throw error
            dialFailed(request, error)
        }
        // The QUIC handshake proved who answered: only the browser named in the QR may be welcomed.
        if (channel.remote != request.browser) {
            channel.close()
            refuse(JoinRefusalCode.UNREACHABLE)
        }
        return channel
    }


    /** Ends [entry] when the browser hangs up or reports a mismatch, or when its time is up. */
    private suspend fun watch(entry: Pending, onTerminal: suspend () -> Unit) {
        val ended = withTimeoutOrNull(JoinPolicy.PENDING_TTL_SEC.seconds) {
            while (true) {
                val frame = entry.channel.receive()
                if (frame == null || JoinFrame.decode(frame) == JoinFrame.Mismatch) break
            }
        }
        if (!pending.remove(entry.id, entry)) return
        val reason = if (ended == null) JoinRefusalCode.EXPIRED else JoinRefusalCode.REFUSED_BY_BROWSER
        if (ended == null) entry.channel.runCatching { send(JoinFrame.encode(JoinFrame.Refused)) }
        endedWith[entry.id] = Ended(reason, nowMs() + REFUSAL_MEMORY_MS)
        event(if (ended == null) "join.expired" else "join.refused_by_browser", entry)
        entry.channel.close()
        runCatching { onTerminal() }
    }

    private fun take(pendingId: PendingJoinId, approverId: TransportPeerId): Pending {
        val now = nowMs()
        endedWith.entries.removeIf { it.value.forgetAtMs <= now }
        val entry = pending[pendingId]?.takeIf { it.approver.nodeId == approverId }
        if (entry == null || !pending.remove(pendingId, entry)) {
            refuse(endedWith[pendingId]?.reason ?: JoinRefusalCode.NOT_FOUND)
        }
        return entry
    }

    private suspend fun finish(entry: Pending, frame: JoinFrame) = withContext(NonCancellable) {
        entry.watcher?.cancel()
        try {
            withTimeoutOrNull(TERMINAL_SEND_MS) { runCatching { entry.channel.send(JoinFrame.encode(frame)) } }
        } finally {
            entry.channel.close()
        }
        Unit
    }

    private fun randomBytes(): ByteArray = ByteArray(JoinRandom.BYTES).also(random::nextBytes)

    private fun event(name: String, entry: Pending) {
        Telemetry.event(
            "IrohJoin", name,
            "browser" attr entry.request.browser.hex,
            "approver" attr entry.approver.nodeId.value,
        )
    }

    companion object {
        const val MAX_PENDING = 8
        const val MAX_PER_APPROVER = 2
        const val MAX_REMEMBERED_NONCES = 1_024
        private const val MS_PER_SEC = 1_000L
        private const val REFUSAL_MEMORY_MS = 60_000L
        private const val TERMINAL_SEND_MS = 2_000L
    }
}

private fun refuse(code: JoinRefusalCode): Nothing = adminError(code.message)

private fun dialFailed(request: JoinRequest, e: Exception): Nothing {
    Telemetry.event(
        "IrohJoin", "join.dial_failed", "browser" attr request.browser.hex,
        "error" attr (e::class.simpleName ?: "error"),
    )
    refuse(JoinRefusalCode.UNREACHABLE)
}
