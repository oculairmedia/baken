package ca.oculair.baken.data.controller.node.iroh.push

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRoutes
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.push.wire.WebPushConfigResponse
import ca.oculair.baken.data.push.wire.WebPushSubscriptionRequest
import ca.oculair.baken.data.push.wire.WebPushWire
import ca.oculair.baken.data.serialization.LettaJson
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Enrollment routes for a host that can deliver encrypted Web Push cards. */
internal object PushRoutes {
    /**
     * [currentPairingGeneration] is the current persisted pairing generation for a peer with
     * chat access, or null if it is unknown or revoked. No caller can select another peer's slot.
     */
    fun forHost(
        vapidPublicKey: String,
        store: PushSubscriptionStore,
        currentPairingGeneration: (String) -> Long?,
        validator: WebPushEndpointValidator = WebPushEndpointValidator(),
    ): AdminRpcRoutes = forHost(vapidPublicKey, store, currentPairingGeneration, PushEnrollmentPolicy(validator))

    internal fun forHost(
        vapidPublicKey: String,
        store: PushSubscriptionStore,
        currentPairingGeneration: (String) -> Long?,
        policy: PushEnrollmentPolicy,
    ): AdminRpcRoutes {
        require(decodePushPublicKey(vapidPublicKey) != null) { "Invalid VAPID public key" }
        return HostPushRoutes(vapidPublicKey, store, currentPairingGeneration, policy)
    }
}

internal class PushEnrollmentPolicy(
    private val validator: WebPushEndpointValidator,
    private val allowsRoute: (ResolvedWebPushEndpoint) -> Boolean = { true },
) {
    fun validate(url: String) {
        val endpoint = validator.resolveEndpoint(url) ?: adminError("invalid_request")
        if (!allowsRoute(endpoint)) adminError("push.subscription.unsupported_proxy")
    }
}

private class HostPushRoutes(
    private val vapidPublicKey: String,
    private val store: PushSubscriptionStore,
    private val currentPairingGeneration: (String) -> Long?,
    private val policy: PushEnrollmentPolicy,
) : AdminRpcRoutes {
    override fun register(router: AdminRpcRouter) {
        router.registerScoped(WebPushWire.CONFIG_GET) { _, context ->
            withContext(Dispatchers.IO) {
                pairedCaller(context)
                LettaJson.adminRpc.encodeToJsonElement(WebPushConfigResponse.serializer(), WebPushConfigResponse(vapidPublicKey, true))
            }
        }
        router.registerScoped(WebPushWire.SUBSCRIPTION_SET) { params, context ->
            withContext(Dispatchers.IO) { set(params, context); JsonNull }
        }
        router.registerScoped(WebPushWire.SUBSCRIPTION_DELETE) { _, context ->
            withContext(Dispatchers.IO) {
                val (peer, generation) = pairedCaller(context)
                store.get(peer)?.takeIf { it.pairingGeneration == generation }?.let(store::deleteIfCurrent)
                JsonNull
            }
        }
        router.featureCapabilities += WebPushWire.CAPABILITY
    }

    private fun set(params: JsonObject?, context: AdminRpcRequestContext) {
        val (peer, generation) = pairedCaller(context)
        val request = decodeRequest(params)
        if (decodePushPublicKey(request.p256dh) == null || decodePushKey(request.auth, 16) == null) {
            adminError("invalid_request")
        }
        policy.validate(request.endpointUrl)
        if (currentPairingGeneration(peer) != generation) adminError("authz.denied")
        try {
            store.upsert(
                WebPushSubscription(
                    peerEndpointId = peer,
                    endpointUrl = request.endpointUrl,
                    p256dh = request.p256dh,
                    auth = request.auth,
                    deviceLabel = request.deviceLabel?.let(::boundedDeviceLabel),
                    updatedAtMs = System.currentTimeMillis(),
                    registrationId = UUID.randomUUID().toString(),
                    pairingGeneration = generation,
                ),
            )
        } catch (_: PushSubscriptionCapacityExceeded) {
            adminError("push.subscription.capacity")
        }
    }

    private fun pairedCaller(context: AdminRpcRequestContext): Pair<String, Long> {
        if (!context.authenticated || !context.pairedDevice) adminError("authz.denied")
        if (!IrohPeerCapabilities.isAllowed(context.grantedCapabilities, IrohPeerCapabilities.CHAT_READ)) {
            adminError("authz.denied")
        }
        val peer = context.authenticatedEndpointId?.takeIf { it.isNotBlank() } ?: adminError("authz.denied")
        return peer to (currentPairingGeneration(peer) ?: adminError("authz.denied"))
    }
}

private fun decodeRequest(params: JsonObject?): WebPushSubscriptionRequest {
    if (params == null || params.keys.any { it !in subscriptionFields }) adminError("invalid_request")
    return try {
        LettaJson.adminRpc.decodeFromJsonElement(WebPushSubscriptionRequest.serializer(), params)
    } catch (_: SerializationException) {
        adminError("invalid_request")
    }
}

private fun boundedDeviceLabel(label: String): String {
    if (label.length <= MAX_LABEL_LENGTH) return label
    val end = if (label[MAX_LABEL_LENGTH - 1].isHighSurrogate()) MAX_LABEL_LENGTH - 1 else MAX_LABEL_LENGTH
    return label.substring(0, end)
}

private val subscriptionFields = setOf("endpointUrl", "p256dh", "auth", "deviceLabel")
private const val MAX_LABEL_LENGTH = 128
