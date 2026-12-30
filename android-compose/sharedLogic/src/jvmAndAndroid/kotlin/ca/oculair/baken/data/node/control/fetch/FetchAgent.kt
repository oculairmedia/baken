package ca.oculair.baken.data.node.control.fetch

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class FetchInput(@SerialName("agent_id") val agentId: String, val epoch: FetchEpoch, val heads: List<String>?)

@Serializable
internal data class FetchEpoch(val n: ULong, val claimant: String)

@Serializable
internal data class FetchResponse(val epoch: FetchEpoch, val heads: List<String>, val targets: List<FetchTarget>)

@Serializable
internal data class FetchTarget(
    @SerialName("node_id") val nodeId: String,
    val name: String?,
    val online: Boolean,
    val check: kotlinx.serialization.json.JsonObject?,
)

internal suspend fun fetch(node: CoreNodeHandle, input: FetchInput, current: () -> Unit): FetchResponse {
    val agent = input.checkedAgent()
    val self = node.address().nodeId
    node.requireOnlineHolder(input.epoch.claimant)
    val heads = node.membership().heads.sorted()
    val row = node.placement(agent) ?: adminError("scope_changed")
    current()
    row.requireUnchanged(input, self)
    if (input.heads == null) {
        return FetchResponse(input.epoch, heads, listOf(FetchTarget(self, null, true, null)))
    }
    if (heads != input.heads) adminError("scope_changed")
    val opened = node.openMove(agent, self, input.epoch.n)
    return FetchResponse(FetchEpoch(opened, self), heads, emptyList())
}

private fun FetchInput.checkedAgent(): AgentId {
    if (agentId.isBlank()) adminError("invalid_params")
    return AgentId(agentId)
}

private suspend fun CoreNodeHandle.requireOnlineHolder(holder: String) {
    val peers = withTimeoutOrNull(3_000L) { presenceViews().first() } ?: adminError("holder_offline")
    if (peers.none { it.nodeId == holder && it.online }) adminError("holder_offline")
}

private fun PlacementStatus.requireUnchanged(input: FetchInput, self: String) {
    if (agentId != input.agentId) adminError("scope_changed")
    if (gate != "not_holder" || state != "active") adminError("scope_changed")
    if (holderNodeId == self || holderNodeId != input.epoch.claimant) adminError("scope_changed")
    if (FetchEpoch(epochN, epochClaimant) != input.epoch) adminError("scope_changed")
}

private suspend fun CoreNodeHandle.openMove(agent: AgentId, self: String, previous: ULong): ULong {
    val opened = try {
        requestMove(agent, CoreNodeId(self))
    } catch (failure: CoreException.Refused) {
        adminError(failure.reason)
    } catch (_: CoreException) {
        adminError("unknown")
    }
    if (opened <= previous) adminError("unknown")
    return opened
}
