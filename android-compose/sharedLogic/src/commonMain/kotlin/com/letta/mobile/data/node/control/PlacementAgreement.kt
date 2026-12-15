package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId

/**
 * A sealed source may already name the destination while it still reports the old epoch.
 * Only an active placement with a different holder can be corroborated on a second host.
 */
internal fun PlacementResponse.redirectedEpoch(agent: AgentId): ControlEpoch? {
    if (gate != ControlGate.NotHolder || !coreIdentity.matches(nodeId)) return null
    return placement?.activeEpoch(agent)?.takeUnless { it.claimant == nodeId }
}

/** The destination must be the serving core and admit the same agent in the exact epoch. */
internal fun PlacementResponse.confirmsHolder(agent: AgentId, expected: ControlEpoch): Boolean =
    gate == ControlGate.Active && nodeId == expected.claimant && placement?.activeEpoch(agent) == expected

private fun ControlPlacement.activeEpoch(agent: AgentId): ControlEpoch? {
    if (agentId != agent.value || state != ControlState.Active || retryAfterMs != null) return null
    return epoch.takeIf { it.n > 0uL && it.claimant == holderNodeId && coreIdentity.matches(it.claimant) }
}

private val coreIdentity = Regex("[0-9a-f]{64}")
