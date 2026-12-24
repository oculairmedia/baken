package ca.oculair.baken.data.transport.iroh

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
