package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import java.net.InetAddress
import java.nio.file.Path

/** Real push routes with a disposable store, a fixed public point, and no external DNS. */
internal fun pushContractRoutes(directory: Path, enrolled: Boolean): AdminRpcRoutes {
    val store = FilePushSubscriptionStore(directory)
    if (enrolled) {
        store.upsert(
            WebPushSubscription(
                peerEndpointId = CONTRACT_PHONE,
                endpointUrl = "https://push.example.test/subscription",
                p256dh = CONTRACT_PUBLIC_POINT,
                auth = "AAAAAAAAAAAAAAAAAAAAAA",
                updatedAtMs = 0,
                registrationId = "contract-registration",
                pairingGeneration = CONTRACT_GENERATION,
            ),
        )
    }
    return PushRoutes.forHost(CONTRACT_PUBLIC_POINT, store, { id -> CONTRACT_GENERATION.takeIf { id == CONTRACT_PHONE } }, fixtureDns)
}

private val fixtureDns = WebPushEndpointValidator(resolve = { host ->
    listOf(InetAddress.getByAddress(when (host) {
        "push.example.test" -> byteArrayOf(8, 8, 4, 4)
        "private.example.test" -> byteArrayOf(10, 1, 2, 3)
        else -> error("Unexpected fixture DNS lookup")
    }))
})

private const val CONTRACT_PHONE = "contract-phone"
private const val CONTRACT_GENERATION = 1L
private const val CONTRACT_PUBLIC_POINT = "BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU"
