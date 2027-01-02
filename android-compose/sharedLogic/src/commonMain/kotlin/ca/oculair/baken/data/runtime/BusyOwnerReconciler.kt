package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.effect.Effect

import ca.oculair.baken.data.turn.TurnMachine.Event

import ca.oculair.baken.data.turn.TurnLeasePhase
import ca.oculair.baken.data.turn.BusyAction
import ca.oculair.baken.data.turn.busyAction

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.Job

/**
 * Busy-path recovery for ONE runtime key. Clears a
 * dead owner ONLY on the server's own evidence ([TurnOwnerLivenessProbe]), and only by cancelling
 * and joining that owner's job, never by force-unlocking. Preparing/Starting/Queued leases are
 * locally alive and are never probed.
 */
internal class BusyOwnerReconciler(
    private val probe: TurnOwnerLivenessProbe,
    private val otherBusyKeys: (TurnRuntimeKey) -> List<TurnRuntimeKey>,
) {
    /**
     * Installs [lease] in [slot]. A busy slot is taken over only when [reconcile] proves its
     * owner dead (the server's loop is idle); otherwise the turn is rejected with [rejectSameKey].
     */
    suspend fun acquireOrReject(slot: TurnLeaseSlot, lease: TurnLease) {
        if (slot.acquire(lease)) return
        if (reconcile(slot) && slot.acquire(lease)) return
        rejectSameKey(slot, lease)
    }

    /** True when a dead owner was released and a successor may now acquire [slot]. */
    private suspend fun reconcile(slot: TurnLeaseSlot): Boolean {
        val owner = slot.lease ?: return false
        if (busyAction(owner.phase) != BusyAction.Probe) return false
        val scope = slot.runtimeScope ?: AppServerRuntimeScope(slot.key.agentId, slot.key.conversationId)
        val liveness = probe.probe(scope)
        Telemetry.event(
            "AppServerTurnEngine", "activeTurn.reconciled",
            "key" attr slot.key.toString(),
            "leaseToken" attr owner.token,
            "ownerPhase" attr owner.phase.name,
            "liveness" attr liveness.name,
        )
        if (busyAction(owner.phase, liveness) != BusyAction.Retire) return false
        return releaseDeadOwner(slot, owner)
    }

    /**
     * SENSING: the LEGITIMATE busy, a second turn for the SAME
     * {agent, conversation} runtime. letta-code permits at most one active turn per runtime, so
     * this rejection of [rejected] preserves the server contract rather than serializing the app.
     */
    private fun rejectSameKey(slot: TurnLeaseSlot, rejected: TurnLease): Nothing {
        val holder = slot.lease
        Telemetry.event(
            "AppServerTurnEngine", "activeTurn.rejectedSameKey",
            "key" attr slot.key.toString(),
            "rejectedLeaseToken" attr rejected.token,
            "ownerLeaseToken" attr holder?.token,
            "ownerPhase" attr holder?.phase?.name,
            "ownerRunId" attr (holder?.runId ?: "<none>"),
            "ownerHeldForMs" attr holder?.acquiredAtMs?.let { rejected.acquiredAtMs - it },
            "otherBusyKeys" attr otherBusyKeys(slot.key).joinToString(",") { it.toString() },
            level = Telemetry.Level.WARN,
        )
        throw IllegalStateException(
            "An App Server turn is already active for ${rejected.agentId}/${rejected.conversationId}.",
        )
    }

    private suspend fun releaseDeadOwner(slot: TurnLeaseSlot, probed: TurnLease): Boolean {
        // The owner's lease object may have changed during the probe (the replayed frames reach
        // its collector too), so retire whatever lease still carries the probed token. If the
        // owner ended on its own meanwhile, the slot is free for the caller to retry.
        val owner = retireLease(slot, probed.token) ?: return slot.lease?.token != probed.token
        // Cancel and join the owning structured scope before admitting a successor. The cause
        // tells the owner's release path there is no server turn left to abort.
        cancelOwnerScope(owner.ownerJob)
        // The owner's finally may already have cleared the retiring lease via token match.
        clearSlotOwner(slot, owner)
        // SENSING (b, letta-mobile-8xxzv): this lease ended via the reconciler, NOT via a
        // terminal frame. Scoped to ONE key so it also proves it never reaches across runtimes.
        Telemetry.event(
            "AppServerTurnEngine", "activeTurn.releasedByReconciler",
            "key" attr slot.key.toString(),
            "leaseToken" attr owner.token,
            "runId" attr (owner.runId ?: "<none>"),
            "reason" attr "loop_waiting_on_input",
            "lastTerminal" attr (owner.lastTerminal ?: "<none>"),
            "otherBusyKeys" attr otherBusyKeys(slot.key).joinToString(",") { it.toString() },
            level = Telemetry.Level.WARN,
        )
        return slot.lease?.token != owner.token
    }

    private suspend fun cancelOwnerScope(job: Job?) {
        if (job == null) return
        job.cancel(DeadOwnerReleasedCancellation())
        runCatching { job.join() }
    }

    private fun clearSlotOwner(slot: TurnLeaseSlot, owner: TurnLease) {
        slot.apply(Event.Release(owner.token))
    }

    /** Moves the live lease with [token] to Retiring; null when no such live lease remains. */
    private fun retireLease(slot: TurnLeaseSlot, token: Long): TurnLease? {
        while (true) {
            val current = slot.lease ?: return null
            if (current.token != token) return null
            if (current.isEnding) return null
            if (ca.oculair.baken.data.turn.effect.Effect.Retired in slot.apply(Event.Retire(token, current.phase)).effects) return current
        }
    }
}
