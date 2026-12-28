package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.transport.identity.TransportPeerId
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.IrohException
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel

internal const val HOLDER_TURNS = "baken/holder-turns/1"

internal interface HolderLink {
    val peer: String
    suspend fun <T> turn(exchange: suspend (DeviceJoinChannel) -> T): T
    suspend fun awaitClosed()
    fun close()
}

internal fun irohHolderHandler(
    authorized: (String) -> Boolean,
    serve: suspend (HolderLink) -> Unit,
): IrohNodeProtocolHandler = object : IrohNodeProtocolHandler {
    override val alpn = HOLDER_TURNS.encodeToByteArray()
    override fun authorize(remoteEndpointId: TransportPeerId) = authorized(remoteEndpointId.value)

    override suspend fun accept(connection: Connection, remoteEndpointId: TransportPeerId) {
        useHolderLink(connection, opensStream = true, serve)
    }
}

internal suspend fun dialIrohHolderLink(key: ByteArray, ticket: String, serve: suspend (HolderLink) -> Unit) {
    withDeviceEndpoint(key, ticket) { endpoint, remote ->
        dialIrohHolderLink(endpoint, remote, serve)
        "PENDING"
    }
}

internal suspend fun dialIrohHolderLink(endpoint: Endpoint, remote: EndpointAddr, serve: suspend (HolderLink) -> Unit) {
    val connection = try {
        connectWithin(null, { it.endDeviceJoin(); it.close() }) { endpoint.connect(remote, HOLDER_TURNS.encodeToByteArray()) }
    } catch (_: IrohException) {
        null
    } ?: return
    useHolderLink(connection, opensStream = false, serve)
}

private suspend fun useHolderLink(connection: Connection, opensStream: Boolean, serve: suspend (HolderLink) -> Unit) {
    connection.use {
        try { serve(IrohHolderLink(connection, opensStream)) } finally { connection.endDeviceJoin() }
    }
}

private class IrohHolderLink(private val connection: Connection, private val opensStream: Boolean) : HolderLink {
    override val peer = connection.authenticatedShell()

    override suspend fun <T> turn(exchange: suspend (DeviceJoinChannel) -> T): T {
        val stream = IrohDeviceJoinChannel(connection, HOLDER_TURNS, opensStream)
        return try {
            stream.stream()
            exchange(stream)
        } finally {
            stream.release()
        }
    }

    override suspend fun awaitClosed() {
        try { connection.closed() } catch (_: IrohException) { return }
    }

    override fun close() = connection.endDeviceJoin()
}
