package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import java.nio.file.Path

/** Binds JVM key persistence and HTTP transport to the shared composition. */
object JvmWebPushHostFactory : WebPushHostFactory {
    override fun open(stateDirectory: Path, pairing: IrohPairingService): WebPushHost {
        val keys = HostVapidKeyStore(stateDirectory)
        val subscriptions = FilePushSubscriptionStore(stateDirectory)
        return WebPushHost(
            routes = PushRoutes.forHost(keys.vapidPublicKeyBase64Url, subscriptions, { id ->
                pairing.peer(id)?.takeIf { IrohPeerCapabilities.isAllowed(it.capabilities, IrohPeerCapabilities.CHAT_READ) }
                    ?.pairedAtMs
            }),
            subscriptions = subscriptions,
            sender = keys.sender(),
        )
    }
}
