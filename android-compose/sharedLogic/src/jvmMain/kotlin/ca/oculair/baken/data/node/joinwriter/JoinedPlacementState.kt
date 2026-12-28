package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame

/** Interpret snapshots under the session lock, retaining ownership when the input is unknown. */
internal class JoinedPlacementState {
    var self: String? = null
    @Volatile var held = emptySet<AgentId>()
        private set
    private var rows: List<LocalPlacement>? = null
    val known get() = rows != null
    val canStart get() = held.isNotEmpty() && rows?.none(::localMove) == true
    val shouldStop get() = held.isEmpty() && rows?.none(::localMove) == true

    fun update(snapshot: List<LocalPlacement>?) {
        rows = snapshot?.takeUnless { it.any(::unknown) }
        val records = rows ?: return
        held = records.filter(::heldHere).mapTo(mutableSetOf()) { AgentId(checkNotNull(it.agentId)) }
    }

    fun resolved(agent: AgentId) = rows?.none { it.agentId == agent.value && it.unresolvedMove() } == true

    fun authorizes(request: HolderTurnFrame.Request): Boolean {
        val records = rows ?: return false
        if (records.any { it.holderNodeId == self && it.unresolvedMove() }) return false
        val row = records.singleOrNull { it.agentId == request.agent.value } ?: return false
        return heldHere(row) && row.epochN == request.epoch && row.epochClaimant == request.claimant.hex
    }

    private fun heldHere(row: LocalPlacement) = row.holderNodeId == self && row.isActive()
    private fun localMove(row: LocalPlacement) = row.holderNodeId == self && row.moveInProgress
}

private fun unknown(row: LocalPlacement) = row.agentId == null || row.state == "unknown"
private fun LocalPlacement.isActive() = state == "active" && gate == "active" && !recovering
private fun LocalPlacement.unresolvedMove() = recovering || moveInProgress || gate == "moving"
