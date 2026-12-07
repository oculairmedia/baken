package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import java.nio.file.Path

/** The platform binding for the subscription routes and Web Push sender on a paired host. */
fun interface WebPushHostFactory {
    /** Opens push state in [stateDirectory] using the endpoint's live [pairing] authority. */
    fun open(stateDirectory: Path, pairing: IrohPairingService): WebPushHost
}

/** Resources shared by registration and delivery on one host. */
class WebPushHost(
    internal val routes: AdminRpcRoutes,
    internal val subscriptions: PushSubscriptionStore,
    internal val sender: WebPushSender,
)
