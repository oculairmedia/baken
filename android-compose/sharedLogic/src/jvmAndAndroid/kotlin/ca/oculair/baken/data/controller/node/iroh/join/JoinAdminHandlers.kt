package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinAdminWire
import ca.oculair.baken.data.pairing.join.JoinRefusalCode
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.data.pairing.join.PendingJoinId
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The admin_rpc routes that sign a browser in from a paired device ([JoinAdminWire]). The gate admits a
 * caller holding devices.approve (or admin.full); these handlers take the caller's identity, grant and agent
 * scope from the serving connection, never from parameters.
 */
object JoinAdminHandlers {
    fun register(router: AdminRpcRouter, joins: PendingJoins) = register(router, joins, null)

    internal fun register(router: AdminRpcRouter, joins: PendingJoins, nearby: NearbyJoinCoordinator?) {
        router.registerScoped(JoinAdminWire.ADMIT) { params, context ->
            val started = joins.admit(params.requireString(JoinAdminWire.LINK), approverOf(context))
            buildJsonObject {
                put(JoinAdminWire.PENDING_ID, started.pendingId.value)
                put(JoinAdminWire.HOST_NODE_ID, started.host.hex)
                put(JoinAdminWire.HOST_NONCE, started.hostNonce.text)
                put(JoinAdminWire.BROWSER_NODE_ID, started.request.browser.hex)
                put(JoinAdminWire.NAME, started.request.displayName)
            }
        }
        router.registerScoped(JoinAdminWire.CONFIRM) { params, context ->
            val requestId = params.stringOrNull("requestId")?.let(::NearbyRequestId)
            val chosen = JoinAccess.of(params?.get(JoinAdminWire.ACCESS)?.jsonPrimitive?.contentOrNull)
            val peer = if (requestId != null && nearby != null) {
                // The approving device picks the access; without a choice the requester's own request stands.
                val decision = NearbyJoinCoordinator.Decision(params.requireHostNonce(), chosen, params.agentIdsOrNull())
                nearby.confirm(requestId, NearbyJoinAdminHandlers.callerOf(context), decision)
            } else {
                val access = chosen ?: JoinAccess.CHAT
                joins.confirm(PendingJoinId(params.requireString(JoinAdminWire.PENDING_ID)), approverOf(context).nodeId, access)
            }
            buildJsonObject {
                put(JoinAdminWire.NODE_ID, peer.nodeId)
                put(JoinAdminWire.NAME, peer.name)
                put(JoinAdminWire.CAPABILITIES, buildJsonArray { peer.capabilities.sorted().forEach { add(JsonPrimitive(it)) } })
                // Echoed so the approver can tell its picked agents were applied (an older host leaves this out).
                peer.agentIds?.let { ids -> put(JoinAdminWire.AGENT_IDS, buildJsonArray { ids.sorted().forEach { add(JsonPrimitive(it)) } }) }
            }
        }
        router.registerScoped(JoinAdminWire.CANCEL) { params, context ->
            val requestId = params.stringOrNull("requestId")?.let(::NearbyRequestId)
            val cancelled = if (requestId != null && nearby != null) {
                nearby.cancelClaim(requestId, NearbyJoinAdminHandlers.callerOf(context), params.requireHostNonce())
            } else {
                joins.cancel(PendingJoinId(params.requireString(JoinAdminWire.PENDING_ID)), approverOf(context).nodeId)
            }
            buildJsonObject { put(JoinAdminWire.CANCELLED, cancelled) }
        }
        nearby?.let { NearbyJoinAdminHandlers.register(router, it) }
    }

    /**
     * The approving device as its connection proved it. A session with no proven NodeId or no recorded grant
     * (a host-local bootstrap token) cannot approve: the grant cap and the owner check need both.
     */
    private fun approverOf(context: AdminRpcRequestContext): PendingJoins.Approver {
        val nodeId = context.authenticatedEndpointId?.takeIf { it.isNotBlank() }?.let(::TransportPeerId)
        if (nodeId == null || context.grantedCapabilities.isEmpty()) adminError(JoinRefusalCode.NOT_ALLOWED.message)
        return PendingJoins.Approver(nodeId, context.grantedCapabilities, context.authorizedAgentIds)
    }

    /** The agents the approver picked; absent or empty keeps its own scope. */
    private fun JsonObject?.agentIdsOrNull(): Set<String>? =
        (this?.get(JoinAdminWire.AGENT_IDS) as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) }
            ?.toSet()?.takeIf { it.isNotEmpty() }

    private fun JsonObject?.stringOrNull(key: String): String? =
        this?.get(key)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    /** A nearby decision names the live claim it reviewed by the host nonce that claim returned. */
    private fun JsonObject?.requireHostNonce(): HostNonce =
        stringOrNull(NearbyJoinAdminWire.HOST_NONCE)?.let(HostNonce::parse) ?: adminError(JoinRefusalCode.NOT_ALLOWED.message)

    private fun JsonObject?.requireString(key: String): String =
        stringOrNull(key) ?: adminError("$key is required")
}
