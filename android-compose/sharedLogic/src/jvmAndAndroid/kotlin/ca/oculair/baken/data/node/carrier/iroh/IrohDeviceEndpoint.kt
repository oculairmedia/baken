package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.node.carrier.HolderLink
import ca.oculair.baken.data.node.carrier.HOLDER_TURNS

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.carrier.withinDeviceJoinAttempt
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransportAdapter
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointOptions
import computer.iroh.IrohException
import computer.iroh.RecvStream
import computer.iroh.RelayMode
import computer.iroh.SendStream

private fun Connection.selectedDevicePath(): String? = runCatching {
    IrohDiagnostics.summarizePaths(paths()).selectedKind.takeIf { it == "direct" || it == "relay" }
}.getOrNull()

internal fun Connection.authenticatedShell(): String = remoteId().use(IrohDiagnostics::endpointIdHex)

/** Dedicated ALPN dial; native failures are untyped and do not imply unsupported protocol. */
internal suspend fun dialIrohDeviceJoin(
    endpoint: Endpoint,
    remote: EndpointAddr,
    protocol: String,
    exchange: suspend (DeviceJoinChannel) -> String,
): String = withinDeviceJoinAttempt {
    val connection = try {
        connectWithin(null, { it.endDeviceJoin(); it.close() }) { endpoint.connect(remote, protocol.encodeToByteArray()) }
    } catch (_: IrohException) {
        null
    } ?: return@withinDeviceJoinAttempt "PENDING"
    useIrohDeviceJoin(connection, protocol, opensStream = protocol == "baken/device-resume/1", exchange)
}

/** Dispatch hands off a fully authenticated connection, with its negotiated ALPN. */
internal suspend fun useIrohDeviceJoin(
    connection: Connection,
    protocol: String,
    opensStream: Boolean,
    exchange: suspend (DeviceJoinChannel) -> String,
): String = connection.use {
    val channel = IrohDeviceJoinChannel(connection, protocol, opensStream)
    try {
        exchange(channel)
    } finally {
        try { channel.close() } finally { channel.release() }
    }
}

internal class IrohDeviceJoinChannel(
    private val connection: Connection,
    override val protocol: String,
    private val opensStream: Boolean,
) : DeviceJoinChannel {
    override val peer = connection.authenticatedShell()
    override fun selectedPath() = connection.selectedDevicePath()
    private var stream: BiStream? = null
    private var recv: RecvStream? = null
    private var send: SendStream? = null

    internal suspend fun stream() = stream ?: (if (opensStream) connection.openBi() else connection.acceptBi()).also { stream = it }

    override suspend fun readFrame(limit: Int): String? = deviceJoinIo {
        val reader = recv ?: stream().recv().also { recv = it }
        val length = reader.joinFrameLength(limit) ?: return@deviceJoinIo null
        decodeJoinText(checkNotNull(reader.joinBytes(length)))
    }

    override suspend fun writeFrame(text: String, limit: Int) = deviceJoinIo {
        val writer = send ?: stream().send().also { send = it }
        IrohFrameCodec.write(writer, text, limit)
    }

    override suspend fun finish() = deviceJoinIo {
        val writer = send ?: stream().send().also { send = it }
        writer.finish()
    }

    override suspend fun awaitClosed() {
        try { connection.closed() } catch (_: IrohException) { return }
    }

    override fun close() = connection.endDeviceJoin()

    fun release() {
        recv?.close()
        send?.close()
        stream?.close()
    }
}

internal fun Connection.endDeviceJoin() {
    runCatching { close(0L, byteArrayOf()) }
}

private suspend fun RecvStream.joinFrameLength(limit: Int): Int? {
    val header = joinBytes(4, allowEof = true) ?: return null
    val length = header.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 255) }
    if (length > limit) throw DeviceJoinWireFailure(oversized = true)
    if (length == 0L) throw DeviceJoinWireFailure(malformed = true)
    return length.toInt()
}

private fun decodeJoinText(bytes: ByteArray): String = try {
    bytes.decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    throw DeviceJoinWireFailure(malformed = true)
}

private suspend fun RecvStream.joinBytes(length: Int, allowEof: Boolean = false): ByteArray? {
    val bytes = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val chunk = read(minOf(8192, length - offset).toUInt())
        if (chunk.isEmpty()) {
            if (offset == 0 && allowEof) return null
            throw DeviceJoinWireFailure()
        }
        chunk.copyInto(bytes, offset)
        offset += chunk.size
    }
    return bytes
}

private inline fun <T> deviceJoinIo(block: () -> T): T = try {
    block()
} catch (_: IrohException) {
    throw DeviceJoinWireFailure()
} catch (_: IrohFrameCodec.FrameTooLargeException) {
    throw DeviceJoinWireFailure(oversized = true)
}

/** Bind the persisted Desktop shell identity, with no listening ALPNs. */
internal suspend fun dialIrohDeviceJoin(
    key: ByteArray,
    ticket: String,
    protocol: String,
    exchange: suspend (DeviceJoinChannel) -> String,
): String {
    return withDeviceEndpoint(key, ticket) { endpoint, remote ->
        dialIrohDeviceJoin(endpoint, remote, protocol, exchange)
    }
}

internal suspend fun withDeviceEndpoint(
    key: ByteArray, ticket: String, exchange: suspend (Endpoint, EndpointAddr) -> String,
): String {
    val remote = runCatching {
        IrohAppServerTransportAdapter.parseIrohAddress(IrohChannelTransport.normalizeIrohAddress(ticket))
    }.getOrElse { error ->
        if (error !is Exception) throw error
        return "CONFLICT"
    }
    val endpoint = try {
        Endpoint.bind(EndpointOptions(relayMode = RelayMode.defaultMode(), secretKey = key))
    } catch (_: IrohException) {
        return "PENDING"
    }
    return endpoint.use {
        try {
            exchange(endpoint, remote)
        } finally {
            endpoint.close()
        }
    }
}

internal fun irohDeviceJoinHandler(
    protocol: String,
    opensStream: Boolean,
    authorized: (String) -> Boolean,
    exchange: suspend (DeviceJoinChannel) -> String,
): ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler =
    object : ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler {
        override val alpn = protocol.encodeToByteArray()
        override fun authorize(remoteEndpointId: ca.oculair.baken.data.transport.identity.TransportPeerId) =
            authorized(remoteEndpointId.value)

        override suspend fun accept(
            connection: Connection,
            remoteEndpointId: ca.oculair.baken.data.transport.identity.TransportPeerId,
        ) {
            useIrohDeviceJoin(connection, protocol, opensStream, exchange)
        }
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

internal class IrohDeviceProtocols(private val endpoint: Endpoint, private val remote: EndpointAddr) {
    suspend fun join(protocol: String, use: suspend (DeviceJoinChannel) -> String) =
        dialIrohDeviceJoin(endpoint, remote, protocol, use)

    suspend fun holder(serve: suspend (HolderLink) -> Unit) = dialIrohHolderLink(endpoint, remote, serve)
}

internal suspend fun withIrohDeviceProtocols(
    key: ByteArray, ticket: String, use: suspend (IrohDeviceProtocols) -> String,
): String = withDeviceEndpoint(key, ticket) { endpoint, remote -> use(IrohDeviceProtocols(endpoint, remote)) }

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
    override fun selectedPath() = connection.selectedDevicePath()

    override suspend fun <T> turn(exchange: suspend (DeviceJoinChannel) -> T): T =
        withStream(HOLDER_TURNS, opensStream, exchange)


    private suspend fun <T> withStream(
        protocol: String, opens: Boolean, exchange: suspend (DeviceJoinChannel) -> T,
    ): T {
        val stream = IrohDeviceJoinChannel(connection, protocol, opens)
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
