package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal suspend fun withHolderLoopback(
    handler: IrohNodeProtocolHandler,
    serverKey: ByteArray,
    clientKey: ByteArray,
    peer: TransportPeerId,
    serve: suspend (HolderLink) -> Unit,
    exercise: suspend () -> Unit,
) = coroutineScope {
    withLoopbackEndpoint(listOf(handler.alpn), serverKey) { server ->
        withLoopbackEndpoint(emptyList(), clientKey) { client ->
            val incoming = launch { server.acceptHolder(handler, peer) }
            val outgoing = launch { client.dialHolder(server, serve) }
            try {
                exercise()
            } finally {
                withContext(NonCancellable) {
                    outgoing.cancel()
                    incoming.cancelAndJoin()
                    outgoing.join()
                }
            }
        }
    }
}
