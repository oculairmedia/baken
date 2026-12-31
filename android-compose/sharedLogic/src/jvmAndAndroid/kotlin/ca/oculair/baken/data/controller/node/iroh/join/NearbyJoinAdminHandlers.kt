package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.pairing.join.JoinRefusalCode
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Authenticated review routes for requester-initiated joins. */
internal object NearbyJoinAdminHandlers {
    fun register(router: AdminRpcRouter, coordinator: NearbyJoinCoordinator) {
        router.featureCapabilities += NearbyJoinAdminWire.CAPABILITY
        if (coordinator.notifyApprovers != null) router.featureCapabilities += NearbyJoinAdminWire.PUSH_CAPABILITY
        // pair.join.confirm (JoinAdminHandlers) applies picked agents in the admission and echoes them.
        router.featureCapabilities += NearbyJoinAdminWire.PICK_AGENTS_CAPABILITY
        router.registerScoped(NearbyJoinAdminWire.REQUESTS) { _, context ->
            val caller = callerOf(context)
            buildJsonObject {
                put(NearbyJoinAdminWire.REQUESTS_KEY, buildJsonArray {
                    coordinator.requests(caller).forEach { request -> add(requestJson(request)) }
                })
            }
        }
        router.registerScoped(NearbyJoinAdminWire.CLAIM) { params, context ->
            val claimed = coordinator.claim(NearbyRequestId(params.requireRequestId()), callerOf(context))
            buildJsonObject {
                put(NearbyJoinAdminWire.REQUEST_ID, claimed.request.requestId.value)
                put(NearbyJoinAdminWire.HOST_NODE_ID, claimed.started.host.hex)
                put(NearbyJoinAdminWire.HOST_NONCE, claimed.started.hostNonce.text)
                put(NearbyJoinAdminWire.REQUESTER_NONCE, claimed.request.nonce)
                put(NearbyJoinAdminWire.REQUESTER_NODE_ID, claimed.request.requester.hex)
                put(NearbyJoinAdminWire.NAME, claimed.request.displayName)
                put(NearbyJoinAdminWire.CREATED_AT_SEC, claimed.request.createdAtSec)
                put(NearbyJoinAdminWire.EXPIRES_AT_SEC, claimed.request.expiresAtSec)
                // Relative, so the approver times the claim out without comparing clocks across devices.
                put(NearbyJoinAdminWire.EXPIRES_IN_SEC, claimed.remainingMs / MS_PER_SEC)
                put(NearbyJoinAdminWire.REQUESTED_ACCESS, claimed.request.requestedAccess.wire)
            }
        }
    }

    fun callerOf(context: AdminRpcRequestContext): TransportPeerId {
        val refresh = context.refreshFromConnection
        val live = if (refresh == null) context else refresh() ?: adminError(JoinRefusalCode.NOT_ALLOWED.message)
        val nodeId = live.authenticatedEndpointId?.takeIf { live.authenticated && live.pairedDevice && it.isNotBlank() }
        val allowed = IrohPeerCapabilities.DEVICES_APPROVE in live.grantedCapabilities ||
            IrohPeerCapabilities.ADMIN_FULL in live.grantedCapabilities
        if (nodeId == null || !allowed) adminError(JoinRefusalCode.NOT_ALLOWED.message)
        return TransportPeerId(nodeId)
    }

    private fun requestJson(request: NearbyJoinQueue.Request) = buildJsonObject {
        put(NearbyJoinAdminWire.REQUEST_ID, request.requestId.value)
        put(NearbyJoinAdminWire.REQUESTER_NODE_ID, request.requester.hex)
        put(NearbyJoinAdminWire.NAME, request.displayName)
        put(NearbyJoinAdminWire.CREATED_AT_SEC, request.createdAtSec)
        put(NearbyJoinAdminWire.EXPIRES_AT_SEC, request.expiresAtSec)
        put(NearbyJoinAdminWire.REQUESTED_ACCESS, request.requestedAccess.wire)
        put(NearbyJoinAdminWire.CLAIMED, false)
    }

    private const val MS_PER_SEC = 1_000L

    private fun JsonObject?.requireRequestId(): String =
        this?.get(NearbyJoinAdminWire.REQUEST_ID)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: adminError("${NearbyJoinAdminWire.REQUEST_ID} is required")
}
