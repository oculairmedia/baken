package ca.oculair.baken.data.node.placement.remote

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Host handler for read-only [NODE_PLACEMENT_VIEW] (d0oir.133): requires an authenticated session authorized for the
 * requested `agent_id`, never dials peers on read, and returns only display names, online flags, and eligibility.
 */
internal suspend fun serveRemotePlacementView(
    params: JsonObject?,
    context: AdminRpcRequestContext,
    currentNode: () -> CoreNodeHandle?,
): JsonElement {
    if (!context.authenticated) adminError("unauthorized")
    val rawId = (params?.get("agent_id") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (rawId.isEmpty()) adminError("invalid_params")
    val allowed = context.authorizedAgentIds
    if (allowed != null && rawId !in allowed) adminError("unauthorized")
    val node = currentNode()?.takeIf { it.isRunning } ?: adminError("core_off")
    val response = try {
        readRemotePlacementView(node, AgentId(rawId))
    } catch (_: CoreException.NotRunning) {
        adminError("core_off")
    } catch (_: CoreException.Stopped) {
        adminError("core_off")
    }
    return Json.encodeToJsonElement(RemotePlacementViewResponse.serializer(), response)
}

private suspend fun readRemotePlacementView(node: CoreNodeHandle, id: AgentId): RemotePlacementViewResponse {
    val hostNodeId = node.address().nodeId
    val status = node.placement(id)
    val view = withTimeoutOrNull(READ_TIMEOUT) { node.membershipViews().first() }
    val presenceById = withTimeoutOrNull(READ_TIMEOUT) { node.presenceViews().first() }
        .orEmpty()
        .associateBy { it.nodeId }
    val replication = withTimeoutOrNull(READ_TIMEOUT) { node.replication(id).first() }
    val membersById = view?.members?.associateBy { it.nodeId }.orEmpty()
    val snapshot = status?.let { placement ->
        val holderId = placement.holderNodeId
        val holderPresence = holderId?.let(presenceById::get)
        val holderOnline = holderId == hostNodeId || holderPresence?.online == true
        RemotePlacementSnapshot(
            agentId = placement.agentId,
            holderNodeId = holderId,
            holderName = holderId?.let { membersById[it]?.name },
            holderOnline = holderOnline,
            holderLastSeenMs = holderPresence?.lastSeenMs?.takeIf { !holderOnline && it > 0uL }?.toLong(),
            state = placement.state,
            epochN = placement.epochN.toLong(),
            epochClaimant = placement.epochClaimant,
            behind = replication?.behind?.toLong()?.coerceAtLeast(0L) ?: 0L,
        )
    }
    val targets = view?.members.orEmpty()
        .filter { it.status == MemberStatus.ACTIVE }
        .map { member ->
            val isHost = member.nodeId == hostNodeId
            val online = isHost || presenceById[member.nodeId]?.online == true
            val eligible = member.capabilities.containsAll(listOf("node.execute", "store"))
            RemotePlacementTarget(member.nodeId, member.name, online, eligible)
        }
    return RemotePlacementViewResponse(hostNodeId, snapshot, targets)
}

private val READ_TIMEOUT = 2.seconds
