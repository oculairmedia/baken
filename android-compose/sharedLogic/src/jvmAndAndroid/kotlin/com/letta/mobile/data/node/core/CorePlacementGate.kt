package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.InternalException
import com.letta.mobile.core.ffi.PlacementStatus
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.placement.AgentPlacement
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.node.placement.InputAdmission

/**
 * The placement gate over the Rust core this node runs (node-protocol-v1 N-4.6a): an input starts a turn only when
 * the core's gate for its agent reads `active`, or when the core keeps no placement for the agent. [core] is the core
 * running now; with none (or one that has stopped) every input is admitted, as on a node without a core. Any other
 * failure of the core refuses the input as unavailable, so a node never runs a turn its core could not vouch for.
 */
class CorePlacementGate(private val core: () -> CoreNodeAgentControl?) : AgentPlacementGate {
    /** Admits an input for [agent] unless the core's gate for it reads anything but `active`. */
    override suspend fun admission(agent: AgentId): InputAdmission {
        val handle = core() ?: return InputAdmission.Admit
        return try {
            admissionOf(handle.placement(agent))
        } catch (_: CoreException.NotRunning) {
            InputAdmission.Admit
        } catch (_: CoreException) {
            InputAdmission.Unavailable
        } catch (_: InternalException) {
            InputAdmission.Unavailable
        }
    }

    private fun admissionOf(status: PlacementStatus?): InputAdmission =
        if (status == null || status.gate == ACTIVE) InputAdmission.Admit else InputAdmission.Refused(status.toAgentPlacement())

    private companion object {
        const val ACTIVE = "active"
    }
}

/** The P-63 placement object of a core's placement status. */
internal fun PlacementStatus.toAgentPlacement(): AgentPlacement = AgentPlacement(
    agentId = AgentId(agentId),
    holderNodeId = holderNodeId,
    epochN = epochN.toLong(),
    epochClaimant = epochClaimant,
    state = state,
    retryAfterMs = retryAfterMs?.toLong(),
)
