package ca.oculair.baken.data.node.control.fetch

import ca.oculair.baken.core.ffi.CoreException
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
    if (input.agentId.isBlank()) adminError("invalid_params")
    val agent = AgentId(input.agentId)
    val self = node.address().nodeId
    val peers = withTimeoutOrNull(3_000L) { node.presenceViews().first() } ?: adminError("holder_offline")
    if (peers.none { it.nodeId == input.epoch.claimant && it.online }) adminError("holder_offline")
    val heads = node.membership().heads.sorted()
    val row = node.placement(agent) ?: adminError("scope_changed")
    current()
    if (row.agentId != agent.value || row.gate != "not_holder" || row.state != "active") adminError("scope_changed")
    if (row.holderNodeId == self ||
        row.holderNodeId != input.epoch.claimant || FetchEpoch(row.epochN, row.epochClaimant) != input.epoch
    ) adminError("scope_changed")
    if (input.heads == null) {
        return FetchResponse(input.epoch, heads, listOf(FetchTarget(self, null, true, null)))
    }
    if (heads != input.heads) adminError("scope_changed")
    val opened = try {
        node.requestMove(agent, CoreNodeId(self))
    } catch (failure: CoreException.Refused) {
        adminError(failure.reason)
    } catch (_: CoreException) {
        adminError("unknown")
    }
    if (opened <= input.epoch.n) adminError("unknown")
    return FetchResponse(FetchEpoch(opened, self), heads, emptyList())
}
