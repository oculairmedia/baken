package com.letta.mobile.data.node.carrier.iroh

import com.letta.mobile.data.node.carrier.NodeAddress
import com.letta.mobile.data.node.carrier.NodePeerAcceptor
import com.letta.mobile.data.transport.iroh.IrohAppServerTransportAdapter
import com.letta.mobile.data.transport.iroh.IrohDiagnostics
import com.letta.mobile.data.transport.iroh.awaitDirectAddresses
import com.letta.mobile.data.transport.iroh.bindLoopbackEndpoint
import com.letta.mobile.data.transport.iroh.release
import computer.iroh.Endpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/*
 * Every endpoint here binds through the loopback suites' bindLoopbackEndpoint: the loopback interface, relays disabled,
 * the minimal preset (no n0 address lookup or publishing) and a direct address before it is used. A dial names the
 * peer's loopback sockets only, so nothing leaves 127.0.0.1 and no step waits on a lookup.
 */

/** The short dial form of [endpoint] (`<node id hex>@127.0.0.1:port`): its loopback sockets, which it must report. */
internal suspend fun shortAddress(endpoint: Endpoint, nodeHex: String = IrohDiagnostics.endpointIdHex(endpoint.id())): NodeAddress {
    val sockets = awaitDirectAddresses(endpoint)
    val loopback = sockets.filter { it.startsWith("127.") || it.startsWith("[::1]") }
    check(loopback.isNotEmpty()) { "a loopback suite endpoint reports no loopback socket, only $sockets" }
    return NodeAddress("$nodeHex@${loopback.joinToString(",")}")
}

/**
 * A node end of the Iroh carrier on a loopback endpoint: accepts every App Server ALPN connection and serves it to
 * [acceptor] through [serveIrohNodePeer], as a node's accept loop would.
 */
internal class IrohLoopbackNode private constructor(
    val endpoint: Endpoint,
    private val acceptLoop: Job,
) {
    /** Where the carrier dials this node. */
    suspend fun address(): NodeAddress = shortAddress(endpoint)

    /** A well-formed address at this node's sockets naming a node id nobody binds: the dial fails the handshake. */
    suspend fun addressOfAnotherNode(): NodeAddress {
        val stranger = bindLoopbackEndpoint()
        val strangerHex = IrohDiagnostics.endpointIdHex(stranger.addr().id())
        stranger.release()
        return shortAddress(endpoint, strangerHex)
    }

    /** Stops accepting and releases the endpoint. */
    suspend fun stop() {
        acceptLoop.cancel()
        endpoint.release()
    }

    companion object {
        /** Binds the node and starts its accept loop in [scope]. */
        suspend fun start(acceptor: NodePeerAcceptor, scope: CoroutineScope): IrohLoopbackNode {
            val endpoint = bindLoopbackEndpoint(listOf(IrohAppServerTransportAdapter.DEFAULT_ALPN))
            val loop = scope.launch {
                while (isActive) {
                    val incoming = runCatching { endpoint.acceptNext() }.getOrNull() ?: break
                    launch {
                        try {
                            val connection = incoming.accept().connect()
                            serveIrohNodePeer(connection, acceptor)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            // A failed handshake or a link that ended badly: the suite checks what the node saw.
                        }
                    }
                }
            }
            return IrohLoopbackNode(endpoint, loop)
        }
    }
}
