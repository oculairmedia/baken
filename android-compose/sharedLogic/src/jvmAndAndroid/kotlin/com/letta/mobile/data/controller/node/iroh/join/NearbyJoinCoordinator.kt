package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.PairedPeer
import com.letta.mobile.data.pairing.join.JoinChannel
import com.letta.mobile.data.pairing.join.JoinFrame
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinNonce
import com.letta.mobile.data.pairing.join.JoinPolicy
import com.letta.mobile.data.pairing.join.JoinRequest
import com.letta.mobile.data.pairing.join.PendingJoinId
import com.letta.mobile.data.transport.identity.TransportPeerId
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
    data class Claimed(val request: NearbyJoinQueue.Request, val started: PendingJoins.Started)

    private sealed interface State {
        class Inbound(
            val requester: JoinNodeId,
            val channel: JoinChannel,
            val deadlineMs: Long,
            var expiry: Job? = null,
        ) : State
        data class Active(
            val inbound: Inbound,
            val pendingId: PendingJoinId,
            val reviewed: PendingJoins.Approver,
        ) : State {
            val claimant get() = reviewed.nodeId
        }
    }

    private val lock = Any()
    private val states = mutableMapOf<NearbyRequestId, State>()

    suspend fun enqueue(request: NearbyJoinQueue.Request, channel: JoinChannel): NearbyJoinQueue.Queued {
        cleanupExpired()
        if (channel.remote != request.requester) fail(NearbyJoinQueue.Result.NOT_ALLOWED)
        val queued = queue.enqueue(request, channel.remote)
        val deadlineMs = minOf(
            request.expiresAtSec * MS_PER_SEC,
            nowMs() + JoinPolicy.PENDING_TTL_SEC * MS_PER_SEC,
        )
        val inbound = State.Inbound(request.requester, channel, deadlineMs)
        synchronized(lock) {
            if (states.putIfAbsent(request.requestId, inbound) != null) {
                queue.cancel(request.requestId, request.requester)
                fail(NearbyJoinQueue.Result.REPLAYED)
            }
            inbound.expiry = scope.launch {
                delay((deadlineMs - nowMs()).coerceAtLeast(0L))
                expireInbound(request.requestId, inbound)
            }
        }
        return queued
    }

    fun requests(claimant: TransportPeerId): List<NearbyJoinQueue.Request> {
        currentApprover(claimant)
        return queue.requests()
    }

    suspend fun claim(requestId: NearbyRequestId, claimant: TransportPeerId): Claimed {
        cleanupExpired()
        val approver = currentApprover(claimant)
        val request = queue.claim(requestId, claimant)
        val inbound = synchronized(lock) {
            states[requestId] as? State.Inbound
        } ?: run {
            queue.cancelClaim(requestId, claimant)
            fail(NearbyJoinQueue.Result.EXPIRED)
        }
        val joinRequest = JoinRequest(
            browser = request.requester,
            displayName = request.displayName,
            nonce = checkNotNull(JoinNonce.parse(request.nonce)),
            createdAtSec = request.createdAtSec,
        )
        val started = runCatching {
            pending.admitInbound(joinRequest, approver, inbound.channel, inbound.deadlineMs) {
                terminal(requestId, inbound, claimant)
            }
        }.getOrElse { error ->
            synchronized(lock) {
                if (states.remove(requestId, inbound)) queue.cancelClaim(requestId, claimant)
            }
            withContext(NonCancellable) { inbound.channel.close() }
            throw error
        }
        val promoted = synchronized(lock) {
            states.replace(requestId, inbound, State.Active(inbound, started.pendingId, approver)).also {
                if (it) inbound.expiry?.cancel()
            }
        }
        if (!promoted) {
            withContext(NonCancellable) { pending.cancel(started.pendingId, claimant) }
            fail(NearbyJoinQueue.Result.EXPIRED)
        }
        return Claimed(request, started)
    }

    suspend fun confirm(requestId: NearbyRequestId, claimant: TransportPeerId): PairedPeer {
        cleanupExpired()
        val active = owned(requestId, claimant)
        val current = currentApprover(claimant)
        if (current != active.reviewed) {
            cancelClaim(requestId, claimant)
            fail(NearbyJoinQueue.Result.NOT_ALLOWED)
        }
        val request = synchronized(lock) {
            if (states[requestId] !== active) fail(NearbyJoinQueue.Result.EXPIRED)
            queue.complete(requestId, claimant).also { states.remove(requestId) }
        }
        return pending.confirm(active.pendingId, claimant, request.requestedAccess)
    }

    suspend fun cancelClaim(requestId: NearbyRequestId, claimant: TransportPeerId): Boolean {
        cleanupExpired()
        val active = synchronized(lock) { states[requestId] as? State.Active }?.takeIf { it.claimant == claimant }
            ?: return false
        currentApprover(claimant)
        if (!queue.cancelClaim(requestId, claimant)) return false
        synchronized(lock) { states.remove(requestId, active) }
        return pending.cancel(active.pendingId, claimant)
    }

    suspend fun cancelRequester(requestId: NearbyRequestId, requester: JoinNodeId): Boolean {
        cleanupExpired()
        val cancellation = queue.cancel(requestId, requester) ?: return false
        val state = synchronized(lock) { states.remove(requestId) }
        when (state) {
            is State.Inbound -> state.channel.sendTerminal(JoinFrame.Refused)
            is State.Active -> pending.cancel(state.pendingId, checkNotNull(cancellation.claimant))
            null -> Unit
        }
        return true
    }

    internal val retained: Int get() = synchronized(lock) { states.size }

    private suspend fun expireInbound(requestId: NearbyRequestId, inbound: State.Inbound) {
        val removed = synchronized(lock) { states.remove(requestId, inbound) }
        if (!removed) return
        queue.cancel(requestId, inbound.requester)
        withContext(NonCancellable) { inbound.channel.close() }
    }

    private fun terminal(requestId: NearbyRequestId, inbound: State.Inbound, claimant: TransportPeerId) {
        synchronized(lock) {
            val state = states[requestId]
            if (state !== inbound && (state !is State.Active || state.inbound !== inbound)) return
            states.remove(requestId)
            queue.cancelClaim(requestId, claimant)
        }
    }

    internal suspend fun cleanupExpired() {
        val stale = synchronized(lock) {
            states.keys.filterNot(queue::contains).mapNotNull(states::remove)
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

    private companion object {
        const val MS_PER_SEC = 1_000L
    }
}
