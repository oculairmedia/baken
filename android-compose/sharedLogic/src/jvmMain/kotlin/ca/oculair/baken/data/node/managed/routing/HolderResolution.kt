package ca.oculair.baken.data.node.managed.routing

import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeId

internal sealed interface HolderRoute {
    data object Here : HolderRoute
    data object Missing : HolderRoute
    data object Moving : HolderRoute
    data object Offline : HolderRoute
    data object Unknown : HolderRoute
    data class Remote(val shell: String, val epoch: ULong, val claimant: CoreNodeId) : HolderRoute
}

internal fun HolderRoute.reason() = when (this) {
    HolderRoute.Here -> "agent is here"
    HolderRoute.Moving -> "moving; not sent"
    HolderRoute.Offline -> "device offline; not sent"
    else -> "placement unknown; not sent"
}

internal class HolderResolver(
    private val placement: suspend (AgentId) -> PlacementStatus?,
    private val local: () -> String?,
    private val connectedShell: (String) -> String?,
) {
    suspend fun foreign(agent: AgentId): Boolean {
        val holder = placement(agent)?.holderNodeId ?: return false
        val ownCore = local() ?: return false
        return holder != ownCore
    }

    suspend fun resolve(agent: AgentId): HolderRoute {
        val row = placement(agent) ?: return HolderRoute.Missing
        val holder = row.holderNodeId
        return when {
            row.state == "moving" || row.gate == "moving" -> HolderRoute.Moving
            holder == null || row.state != "active" -> HolderRoute.Unknown
            holder == local() -> if (row.gate == "active") HolderRoute.Here else HolderRoute.Unknown
            else -> connectedShell(holder)?.let { HolderRoute.Remote(it, row.epochN, CoreNodeId(row.epochClaimant)) }
                ?: HolderRoute.Offline
        }
    }
}
