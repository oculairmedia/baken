package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId

/**
 * A sealed source may already name the destination while it still reports the old epoch.
 * Only an active placement with a different holder can be corroborated on a second host.
 */
internal fun PlacementResponse.redirectedEpoch(agent: AgentId): ControlEpoch? =
    activeEpoch(agent, ControlGate.NotHolder)?.takeUnless { it.claimant == nodeId }

/** After awaiting the candidate, the original serving core must still name the same holder and epoch. */
internal fun PlacementResponse.reaffirmsRedirect(agent: AgentId, original: PlacementResponse): Boolean {
    val expected = original.redirectedEpoch(agent) ?: return false
    return nodeId == original.nodeId && redirectedEpoch(agent) == expected
}

/** The destination must be the serving core and admit the same agent in the exact epoch. */
internal fun PlacementResponse.confirmsHolder(agent: AgentId, expected: ControlEpoch): Boolean =
    nodeId == expected.claimant && activeEpoch(agent, ControlGate.Active) == expected

private fun PlacementResponse.activeEpoch(agent: AgentId, required: ControlGate): ControlEpoch? {
    if (gate != required || !coreIdentity.matches(nodeId)) return null
    val active = placement?.takeIf { it.isActiveFor(agent) } ?: return null
    return active.epoch.takeIf { it.claimant == active.holderNodeId && it.isValid() }
}

private fun ControlPlacement.isActiveFor(agent: AgentId): Boolean {
    if (agentId.isBlank() || agentId != agent.value) return false
    return state == ControlState.Active && retryAfterMs == null
}

private fun ControlEpoch.isValid(): Boolean = n > 0uL && coreIdentity.matches(claimant)

private val coreIdentity = Regex("[0-9a-f]{64}")
