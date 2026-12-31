package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.join.PendingJoinId
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Bridges a claimed nearby request onto the existing post-dial join path. */
internal class NearbyJoinCoordinator(
    private val queue: NearbyJoinQueue,
    internal val pending: PendingJoins,
    private val pairing: IrohPairingService,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** A claimed request; [remainingMs] is how long the host still waits for the decision, by the host's own clock. */
    data class Claimed(val request: NearbyJoinQueue.Request, val started: PendingJoins.Started, val remainingMs: Long = 0L)

    private sealed interface State {
        val admission: NearbyJoinQueue.Queued

        class Inbound(
            override val admission: NearbyJoinQueue.Queued,
            val requester: JoinNodeId,
            val channel: JoinChannel,
            var expiry: Job? = null,
        ) : State
        data class Active(
            val inbound: Inbound,
            val pendingId: PendingJoinId,
            val hostNonce: HostNonce,
            val reviewed: PendingJoins.Approver,
        ) : State {
            override val admission get() = inbound.admission
            val claimant get() = reviewed.nodeId
        }
    }

    private val lock = Any()
    private val states = mutableMapOf<NearbyRequestId, State>()

    /** Installed before accepting connections. Never hold the admission lock across network writes. */
    var notifyApprovers: (suspend () -> Unit)? = null

    suspend fun enqueue(request: NearbyJoinQueue.Request, channel: JoinChannel): NearbyJoinQueue.Queued {
        cleanupExpired()
        val requester = channel.remote
        if (requester != request.requester) fail(NearbyJoinQueue.Result.NOT_ALLOWED)
        return synchronized(lock) {
            val queued = queue.enqueue(request, requester)
            val inbound = State.Inbound(queued, requester, channel)
            if (states.putIfAbsent(request.requestId, inbound) != null) {
                queue.cancel(queued, requester)
                fail(NearbyJoinQueue.Result.REPLAYED)
            }
            inbound.expiry = scope.launch {
                delay((queued.deadlineMs - nowMs()).coerceAtLeast(0L))
                expireInbound(request.requestId, inbound)
            }
            queued
        }.also { notifyApprovers?.let { notify -> scope.launch { notify() } } }
    }

    fun requests(claimant: TransportPeerId): List<NearbyJoinQueue.Request> {
        currentApprover(claimant)
        return queue.requests()
    }

    suspend fun claim(requestId: NearbyRequestId, claimant: TransportPeerId): Claimed {
        val original = synchronized(lock) { states[requestId] }
        cleanupExpired()
        val approver = currentApprover(claimant)
        val (inbound, request) = synchronized(lock) {
            val state = states[requestId] ?: fail(NearbyJoinQueue.Result.EXPIRED)
            if (state !== original) fail(NearbyJoinQueue.Result.EXPIRED)
            if (state !is State.Inbound) fail(NearbyJoinQueue.Result.CLAIMED)
            state to queue.claim(state.admission, claimant)
        }
        val joinRequest = JoinRequest(
            browser = request.requester,
            displayName = request.displayName,
            nonce = checkNotNull(JoinNonce.parse(request.nonce)),
            createdAtSec = request.createdAtSec,
        )
        val started = runCatching {
            val source = PendingJoins.Inbound(inbound.channel, inbound.admission.deadlineMs)
            pending.admitInbound(joinRequest, approver, source) {
                terminal(requestId, inbound, claimant)
            }
        }.getOrElse { error ->
            synchronized(lock) {
                if (states.remove(requestId, inbound)) queue.cancelClaim(inbound.admission, claimant)
            }
            withContext(NonCancellable) { inbound.channel.close() }
            throw error
        }
        val promoted = synchronized(lock) {
            val active = State.Active(inbound, started.pendingId, started.hostNonce, approver)
            states.replace(requestId, inbound, active).also {
                if (it) inbound.expiry?.cancel()
            }
        }
        if (!promoted) {
            withContext(NonCancellable) { pending.cancel(started.pendingId, claimant) }
            fail(NearbyJoinQueue.Result.EXPIRED)
        }
        return Claimed(request, started, (inbound.admission.deadlineMs - nowMs()).coerceAtLeast(0L))
    }

    /**
     * The approver's decision on a claim it reviewed: the [nonce] that claim returned, and the [access] the approver
     * chose for the new device (null keeps the requester's own request), and the [agentIds] it picked (null: its own
     * scope). The grant and the scope are still capped at the approver's.
     */
    data class Decision(val nonce: HostNonce, val access: JoinAccess? = null, val agentIds: Set<String>? = null)

    suspend fun confirm(requestId: NearbyRequestId, claimant: TransportPeerId, nonce: HostNonce): PairedPeer =
        confirm(requestId, claimant, Decision(nonce))

    suspend fun confirm(requestId: NearbyRequestId, claimant: TransportPeerId, decision: Decision): PairedPeer {
        // Expiry can suspend while refusing a previous channel. Never re-select by ID after that.
        val active = owned(requestId, claimant)
        if (active.hostNonce != decision.nonce) fail(NearbyJoinQueue.Result.NOT_ALLOWED)
        cleanupExpired()
        val current = currentApprover(claimant)
        if (current != active.reviewed) {
            cancelActive(active)
            fail(NearbyJoinQueue.Result.NOT_ALLOWED)
        }
        val request = synchronized(lock) {
            if (states[requestId] !== active) fail(NearbyJoinQueue.Result.EXPIRED)
            queue.complete(active.admission, claimant).also { states.remove(requestId) }
        }
        return pending.confirm(active.pendingId, claimant, decision.access ?: request.requestedAccess, decision.agentIds)
    }

    suspend fun cancelClaim(requestId: NearbyRequestId, claimant: TransportPeerId, nonce: HostNonce): Boolean {
        val active = synchronized(lock) { states[requestId] as? State.Active }?.takeIf { it.claimant == claimant }
            ?: return false
        if (active.hostNonce != nonce) return false
        cleanupExpired()
        return cancelActive(active)
    }

    private suspend fun cancelActive(active: State.Active): Boolean {
        currentApprover(active.claimant)
        synchronized(lock) {
            val requestId = active.admission.requestId
            if (states[requestId] !== active || !queue.cancelClaim(active.admission, active.claimant)) return false
            states.remove(requestId)
        }
        return pending.cancel(active.pendingId, active.claimant)
    }

    /** A late acknowledgement failure belongs to the exact inbound request, even after ID reuse. */
    suspend fun cancelRequester(admission: NearbyJoinQueue.Queued, requester: JoinNodeId): Boolean {
        cleanupExpired()
        val requestId = admission.requestId
        val (state, cancellation) = synchronized(lock) {
            val current = states[requestId]?.takeIf { it.admission === admission } ?: return false
            val cancelled = queue.cancel(admission, requester) ?: return false
            states.remove(requestId)
            current to cancelled
        }
        when (state) {
            is State.Inbound -> state.channel.sendTerminal(JoinFrame.Refused)
            is State.Active -> pending.cancel(state.pendingId, checkNotNull(cancellation.claimant))
        }
        return true
    }

    internal val retained: Int get() = synchronized(lock) { states.size }

    private suspend fun expireInbound(requestId: NearbyRequestId, inbound: State.Inbound) {
        synchronized(lock) {
            if (!states.remove(requestId, inbound)) return
            queue.cancel(inbound.admission, inbound.requester)
        }
        withContext(NonCancellable) { inbound.channel.close() }
    }

    private fun terminal(requestId: NearbyRequestId, inbound: State.Inbound, claimant: TransportPeerId) {
        synchronized(lock) {
            if (states[requestId]?.admission !== inbound.admission) return
            states.remove(requestId)
            queue.cancelClaim(inbound.admission, claimant)
        }
    }

    internal suspend fun cleanupExpired() {
        val stale = synchronized(lock) {
            states.values.filterNot { queue.contains(it.admission) }.mapNotNull { states.remove(it.admission.requestId) }
        }
        withContext(NonCancellable) {
            stale.forEach { state ->
                when (state) {
                    is State.Inbound -> state.channel.close()
                    is State.Active -> pending.cancel(state.pendingId, state.claimant)
                }
            }
        }
    }

    private fun owned(requestId: NearbyRequestId, claimant: TransportPeerId): State.Active =
        synchronized(lock) { states[requestId] as? State.Active }?.takeIf { it.claimant == claimant }
            ?: fail(NearbyJoinQueue.Result.NOT_ALLOWED)

    private fun currentApprover(nodeId: TransportPeerId): PendingJoins.Approver {
        val peer = pairing.peer(nodeId.value) ?: fail(NearbyJoinQueue.Result.NOT_ALLOWED)
        if (IrohPeerCapabilities.ADMIN_FULL !in peer.capabilities &&
            IrohPeerCapabilities.DEVICES_APPROVE !in peer.capabilities
        ) fail(NearbyJoinQueue.Result.NOT_ALLOWED)
        return PendingJoins.Approver(nodeId, peer.capabilities, peer.agentIds)
    }

    private fun fail(result: NearbyJoinQueue.Result): Nothing = throw NearbyJoinQueue.NearbyJoinQueueException(result)
}
