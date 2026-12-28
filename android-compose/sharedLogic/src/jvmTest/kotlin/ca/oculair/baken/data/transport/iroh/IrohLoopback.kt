package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.node.carrier.iroh.HolderLink
import ca.oculair.baken.data.node.carrier.iroh.dialIrohHolderLink
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.iroh.dialIrohDeviceJoin
import ca.oculair.baken.data.node.carrier.iroh.useIrohDeviceJoin
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.data.controller.node.iroh.IrohEndpointBinding
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointTicket
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/*
 * The live Iroh suites dial real QUIC over 127.0.0.1 and nothing else: no relay, no address lookup, no other
 * interface. Every endpoint binds the loopback interface with relays disabled and no n0 address publishing or lookup
 * (a host through IrohRelayConfig.Disabled, a test-owned endpoint through the minimal preset), so the only address it
 * reports is a loopback socket, and it is only dialled once it reports one.
 */

/** The socket every loopback suite endpoint binds: the loopback interface, any free port. */
internal const val LOOPBACK_ANY_PORT = "127.0.0.1:0"

/** The binding of a host [ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint] in a loopback suite. */
internal fun loopbackHostBinding(): IrohEndpointBinding =
    IrohEndpointBinding(relayConfig = IrohRelayConfig.Disabled, bindAddr = LOOPBACK_ANY_PORT)

/**
 * Binds a relay-less, lookup-less endpoint on the loopback interface answering [alpns], once it has a direct address.
 * An endpoint whose address never comes up is released before the failure reaches the caller, which never held it.
 */
internal suspend fun bindLoopbackEndpoint(
    alpns: List<ByteArray> = emptyList(),
    secretKey: ByteArray? = null,
): Endpoint {
    val endpoint = Endpoint.bind(
        EndpointOptions(
            preset = presetMinimal(),
            bindAddr = LOOPBACK_ANY_PORT,
            relayMode = RelayMode.disabled(),
            alpns = alpns,
            secretKey = secretKey,
        ),
    )
    var ready = false
    try {
        awaitDirectAddresses(endpoint)
        ready = true
    } finally {
        if (!ready) withContext(NonCancellable) { endpoint.release() }
    }
    return endpoint
}

/** The direct addresses [endpoint] reports, waiting until it reports one. */
internal suspend fun awaitDirectAddresses(endpoint: Endpoint): List<String> = withTimeout(10.seconds) {
    var direct = endpoint.addr().directAddresses()
    while (direct.isEmpty()) {
        delay(50.milliseconds)
        direct = endpoint.addr().directAddresses()
    }
    direct
}

/** Shuts this endpoint down and releases it, ignoring failures. */
internal suspend fun Endpoint.release() {
    runCatching { shutdown() }
    runCatching { close() }
}

internal fun directTestTicket(identity: ByteArray, directAddress: String): String =
    EndpointTicket.fromAddr(EndpointAddr(EndpointId.fromBytes(identity), null, listOf(directAddress))).toString()

/** Test-only native boundary: callers see public tickets and channel interfaces. */
internal class JoinLoopback private constructor(private val endpoint: Endpoint) {
    fun ticket(): String = EndpointAddr(endpoint.id(), null, endpoint.boundSockets().filter { it.startsWith("127.0.0.1:") })
        .use { EndpointTicket.fromAddr(it).toString() }

    suspend fun accept(exchange: suspend (DeviceJoinChannel) -> String): String {
        val accepting = checkNotNull(endpoint.acceptNext()).accept()
        val protocol = accepting.alpn().decodeToString()
        return useIrohDeviceJoin(accepting.connect(), protocol, protocol != DEVICE_RESUME, exchange)
    }

    suspend fun dial(ticket: String, protocol: String, exchange: suspend (DeviceJoinChannel) -> String): String =
        EndpointTicket.fromString(ticket).endpointAddr().use { address ->
            check(address.relayUrl() == null && address.directAddresses().isNotEmpty())
            check(address.directAddresses().all { it.startsWith("127.0.0.1:") })
            dialIrohDeviceJoin(endpoint, address, protocol, exchange)
        }

    companion object {
        suspend fun <T> bind(seed: ByteArray, protocols: List<String> = emptyList(), block: suspend (JoinLoopback) -> T): T {
            val endpoint = bindLoopbackEndpoint(protocols.map { it.encodeToByteArray() }, seed)
            return try { block(JoinLoopback(endpoint)) } finally { withContext(NonCancellable) { endpoint.release() } }
        }
    }
}

internal suspend fun withHolderLoopback(
    handler: IrohNodeProtocolHandler,
    serverKey: ByteArray,
    clientKey: ByteArray,
    peer: TransportPeerId,
    serve: suspend (HolderLink) -> Unit,
    exercise: suspend () -> Unit,
) = coroutineScope {
    val server = bindLoopbackEndpoint(listOf(handler.alpn), serverKey)
    try {
        val client = bindLoopbackEndpoint(secretKey = clientKey)
        try {
            val incoming = launch { handler.accept(checkNotNull(server.acceptNext()).accept().connect(), peer) }
            val outgoing = launch {
                EndpointAddr(server.id(), null, server.boundSockets().filter { it.startsWith("127.0.0.1:") }).use {
                    dialIrohHolderLink(client, it, serve)
                }
            }
            try {
                exercise()
            } finally {
                withContext(NonCancellable) {
                    outgoing.cancel()
                    incoming.cancelAndJoin()
                    outgoing.join()
                }
            }
        } finally { withContext(NonCancellable) { client.release() } }
    } finally { withContext(NonCancellable) { server.release() } }
}
