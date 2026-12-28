package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.node.carrier.iroh.HolderLink
import ca.oculair.baken.data.node.carrier.iroh.dialIrohHolderLink
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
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
    withEndpoint(listOf(handler.alpn), serverKey) { server ->
        withEndpoint(emptyList(), clientKey) { client ->
            val incoming = launch { handler.accept(checkNotNull(server.acceptNext()).accept().connect(), peer) }
            val outgoing = launch { loopbackAddress(server).use { dialIrohHolderLink(client, it, serve) } }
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

private fun loopbackAddress(endpoint: Endpoint) = EndpointAddr(
    endpoint.id(), null, endpoint.boundSockets().filter { it.startsWith("127.0.0.1:") },
)

private suspend fun withEndpoint(alpns: List<ByteArray>, key: ByteArray, block: suspend (Endpoint) -> Unit) {
    val endpoint = bindLoopbackEndpoint(alpns, key)
    try { block(endpoint) } finally { withContext(NonCancellable) { endpoint.release() } }
}
