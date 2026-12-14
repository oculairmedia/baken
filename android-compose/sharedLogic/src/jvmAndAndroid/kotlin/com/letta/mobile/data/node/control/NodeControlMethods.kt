package com.letta.mobile.data.node.control

import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.PlacementStatus
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.controller.node.iroh.errors.AdminRpcClientError
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.core.CoreNodeId
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** Host routes for unscoped admin pairings only. Resolve the running core afresh on every call. */
internal class NodeControlMethods(
    scope: CoroutineScope,
    private val current: () -> CoreNodeHandle?,
    private val exists: suspend (String) -> Boolean,
) {
    private val moves = MoveRequests<CoreNodeHandle, MoveResponse>(scope)

    fun install(router: AdminRpcRouter) {
        router.registerScoped("node.placement.get") { params, context ->
            serve(context) { node ->
                val id = agent(params)
                val status = node.placement(id)
                PlacementResponse(status?.placement(), status?.gate ?: "ungoverned", node.address().nodeId)
            }
        }
        router.registerScoped("node.agent.adopt") { params, context ->
            serve(context) { node -> adopt(node, agent(params), context) }
        }
        router.registerScoped("node.agent.move") { params, context ->
            serve(context) { node ->
                val request = decode<MoveRequest>(params)
                if (request.agentId.isBlank()) adminError("invalid_params")
                moves.join(node, request) { move(node, request, context) }
            }
        }
    }

    private inline fun <reified T> serve(
        context: AdminRpcRequestContext,
        operation: (CoreNodeHandle) -> T,
    ): JsonElement {
        context.requireAdmin()
        val node = current()?.takeIf { it.isRunning } ?: adminError("core_off")
        return try {
            val result = operation(node)
            context.requireAdmin()
            Json.encodeToJsonElement(result)
        } catch (_: CoreException.NotRunning) {
            adminError("core_off")
        } catch (_: CoreException.Stopped) {
            adminError("core_off")
        } catch (failure: CoreException.MoveAborted) {
            context.requireAdmin()
            throw AdminRpcClientError("move_aborted", failure.reason, failure.detail, failure)
        }
    }

    private fun requireCurrent(node: CoreNodeHandle, context: AdminRpcRequestContext) {
        context.requireAdmin()
        if (node !== current() || !node.isRunning) adminError("core_off")
    }

    private suspend fun adopt(
        node: CoreNodeHandle,
        id: AgentId,
        context: AdminRpcRequestContext,
    ): AdoptResponse {
        // Only the actor can distinguish a failed genesis from an already held agent.
        if (node.placement(id) == null && !exists(id.value)) adminError("unknown_agent")
        requireCurrent(node, context)
        try {
            node.createAgent(id)
        } catch (failure: CoreException.Refused) {
            if (node.placement(id) != null) adminError("already_held")
            throw failure
        }
        return AdoptResponse(node.address().nodeId, checkNotNull(node.placement(id)).epoch())
    }

    private suspend fun move(
        node: CoreNodeHandle,
        request: MoveRequest,
        context: AdminRpcRequestContext,
    ): MoveResponse {
        val id = AgentId(request.agentId)
        val target = request.targetNodeId
        if (node.placement(id)?.gate != "active") adminError("not_holder")
        val active = node.membership().members.any { it.nodeId == target && it.status == MemberStatus.ACTIVE }
        if (!active || target == node.address().nodeId) adminError("unknown_target")
        requireCurrent(node, context)
        val epoch = try {
            node.moveAgent(id, CoreNodeId(target))
        } catch (_: CoreException.Refused) {
            adminError("not_holder")
        }
        return MoveResponse(ControlEpoch(epoch, target))
    }

    private inline fun <reified T> decode(params: JsonObject?): T = try {
        Json.decodeFromJsonElement<T>(params ?: adminError("invalid_params"))
    } catch (_: SerializationException) {
        adminError("invalid_params")
    }

    private fun agent(params: JsonObject?): AgentId =
        AgentId(decode<AgentRequest>(params).agentId.takeIf { it.isNotBlank() } ?: adminError("invalid_params"))

    private fun PlacementStatus.epoch() = ControlEpoch(epochN, epochClaimant)

    private fun PlacementStatus.placement() = ControlPlacement(
        agentId, holderNodeId, epoch(), state, retryAfterMs?.toLong(),
    )
}

private fun AdminRpcRequestContext.requireAdmin() {
    val refresh = refreshFromConnection
    val live = if (refresh == null) this else refresh() ?: adminError("permission_denied")
    if (!unrestricted() || !live.unrestricted() || live.authenticatedEndpointId != authenticatedEndpointId) {
        adminError("permission_denied")
    }
}

private fun AdminRpcRequestContext.unrestricted(): Boolean =
    authenticated && pairedDevice && !authenticatedEndpointId.isNullOrBlank() &&
        authorizedAgentIds == null && authorizedConversationIds == null &&
        IrohPeerCapabilities.ADMIN_FULL in grantedCapabilities
