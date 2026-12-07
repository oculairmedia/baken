package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import java.nio.file.Path

/** Binds JVM key persistence and HTTP transport to the shared composition. */
object JvmWebPushHostFactory : WebPushHostFactory {
    override fun open(stateDirectory: Path, pairing: IrohPairingService): WebPushHost {
        val keys = HostVapidKeyStore(stateDirectory)
        val subscriptions = FilePushSubscriptionStore(stateDirectory)
        val allowedHosts = System.getenv("BAKEN_WEB_PUSH_LAN_HOSTS").orEmpty()
            .split(',').map(String::trim).filter(String::isNotEmpty).toSet()
        val validator = WebPushEndpointValidator(allowHosts = allowedHosts)
        return WebPushHost(
            routes = jvmPushEnrollmentRoutes(keys.vapidPublicKeyBase64Url, subscriptions, { id ->
                pairing.peer(id)?.takeIf { IrohPeerCapabilities.isAllowed(it.capabilities, IrohPeerCapabilities.CHAT_READ) }
                    ?.pairedAtMs
            }, validator),
            subscriptions = subscriptions,
            sender = keys.sender(validator),
        )
    }
}

/** Enrollment probes only route configuration. Delivery checks it again before sending. */
internal fun jvmPushEnrollmentRoutes(
    vapidPublicKey: String,
    store: PushSubscriptionStore,
    currentPairingGeneration: (String) -> Long?,
    validator: WebPushEndpointValidator,
    transport: CioPinnedWebPushTransport = CioPinnedWebPushTransport(),
): AdminRpcRoutes = PushRoutes.forHost(vapidPublicKey, store, currentPairingGeneration, validator) { endpoint ->
    runCatching { transport.allowsRoute(PinnedWebPushRequest(endpoint)) }.getOrDefault(false)
}
