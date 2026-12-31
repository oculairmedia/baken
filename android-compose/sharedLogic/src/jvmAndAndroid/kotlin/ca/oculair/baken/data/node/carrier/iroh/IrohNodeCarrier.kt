package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.carrier.NodeCallLane
import ca.oculair.baken.data.node.carrier.NodeCarrier
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeFrame
import ca.oculair.baken.data.node.carrier.NodeInbound
import ca.oculair.baken.data.node.carrier.NodeLane
import ca.oculair.baken.data.node.carrier.NodeLink
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.node.carrier.NodePeerIdentity
import ca.oculair.baken.data.node.carrier.device.DeviceCarrier
import ca.oculair.baken.data.node.carrier.device.DeviceDial
import ca.oculair.baken.data.node.carrier.device.DeviceProtocol
import ca.oculair.baken.data.node.carrier.device.DeviceProtocols
import ca.oculair.baken.data.node.carrier.device.HOLDER_RECORDS
import ca.oculair.baken.data.node.carrier.device.HOLDER_TURNS
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.node.carrier.withinDeviceJoinAttempt
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransportAdapter
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointOptions
import computer.iroh.IrohException
import computer.iroh.RecvStream
import computer.iroh.RelayMode
import computer.iroh.SendStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Iroh carrier: reaches a node over QUIC from [endpoint], with the ALPN and stream layout the node already serves
 * (first bi-stream control, second push, every later one an `admin_rpc` call lane) and the frame codec the App Server
 * transport uses, so a node needs no change to serve it. Frames over one Iroh frame are split into `frame_part`s and
 * joined again inside the carrier; nobody above it sees them.
 *
 * Addresses are `iroh://<ticket>`, a bare ticket, `<node id hex>@host:port[,host:port]` or a bare node id hex. The
 * link's coroutines run in [scope]; the caller owns [endpoint] and closes it.
 */
internal class IrohNodeCarrier(
    private val endpoint: Endpoint,
    private val scope: CoroutineScope,
    private val alpn: ByteArray = IrohAppServerTransportAdapter.DEFAULT_ALPN,
    /** How long a dial may take before the node counts as unreachable. */
    private val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
) : NodeCarrier {
    @Suppress("TooGenericExceptionCaught") // Any failure opening the streams means the node is unreachable.
    override suspend fun dial(address: NodeAddress): NodeLink {
        val remote = parse(address)
        val connection = connect(remote)
        return try {
            IrohNodeLink.open(connection, scope)
        } catch (error: CancellationException) {
            abandon(connection)
            throw error
        } catch (error: Exception) {
            abandon(connection)
            throw unreachable("streams did not open", error)
        }
    }

    private fun abandon(connection: Connection) {
        runCatching { connection.close(NodeLinkClosure.NORMAL.code, NodeLinkClosure.NORMAL.reason.encodeToByteArray()) }
    }

    private fun parse(address: NodeAddress): EndpointAddr = try {
        IrohAppServerTransportAdapter.parseIrohAddress(IrohChannelTransport.normalizeIrohAddress(address.value))
    } catch (error: IllegalArgumentException) {
        throw unreachable("not an Iroh address", error)
    }

    // Native connection failures are untyped.
    private suspend fun connect(remote: EndpointAddr): Connection {
        val attempt = runCatching { connectWithin(connectTimeout, ::abandon) { endpoint.connect(remote, alpn) } }
        val failure = attempt.exceptionOrNull()
        // Cancellation and errors propagate as they came; any other failure means the node is unreachable.
        if (failure is CancellationException || failure is Error) throw failure
        return attempt.getOrNull()
            ?: throw unreachable(if (failure == null) "connect timed out" else "connect failed", failure)
    }

    private fun unreachable(detail: String, cause: Throwable?): NodeCarrierException {
        val kind = cause?.let { it::class.simpleName } ?: TimeoutCancellationException::class.simpleName
        Telemetry.event(
            "IrohNodeCarrier", "dial.unreachable",
            "detail" attr detail,
            "class" attr kind,
            level = Telemetry.Level.WARN,
        )
        return NodeCarrierException(NodeCarrierFailure.Unreachable("$detail: $kind"))
    }

    companion object {
        /** The default bound on one dial. */
        val DEFAULT_CONNECT_TIMEOUT: Duration = 30.seconds
    }
}

/** A late native result still belongs to this dial until the timeout scope hands it back. */
internal suspend fun connectWithin(
    timeout: Duration?,
    abandon: (Connection) -> Unit,
    connect: suspend () -> Connection,
): Connection? {
    var pending: Connection? = null
    try {
        val open: suspend () -> Connection = {
            connect().also {
                pending = it
                currentCoroutineContext().ensureActive()
            }
        }
        val opened = if (timeout == null) open() else withTimeoutOrNull(timeout) { open() } ?: return null
        currentCoroutineContext().ensureActive()
        pending = null
        return opened
    } finally {
        pending?.let(abandon)
    }
}

/**
 * The shell's end of one Iroh link: the control bi-stream, the push bi-stream (whose send half is finished at once,
 * as the node expects), and one bi-stream per call. The shell may always write `frame_part`s: every node decodes them.
 */
internal class IrohNodeLink private constructor(
    private val connection: Connection,
    private val core: IrohLinkCore,
    control: BiStream,
    push: BiStream,
) : NodeLink {
    private val controlSend: SendStream = control.send()
    private val controlLock = Mutex()
    private val controlFrames = Channel<NodeFrame>(Channel.UNLIMITED)
    private val pushFrames = Channel<NodeFrame>(Channel.UNLIMITED)

    init {
        core.whenEnded {
            controlFrames.close()
            pushFrames.close()
        }
        core.read(control.recv(), controlFrames, { MAX_REASSEMBLED_BYTES }, closeAtEnd = false)
        core.read(push.recv(), pushFrames, { MAX_REASSEMBLED_BYTES }, closeAtEnd = false)
        core.watchConnection()
        core.observeOutbound(connection)
    }

    override val node: NodePeerIdentity = NodePeerIdentity(connection.authenticatedShell())

    override val inbound: Flow<NodeInbound> = merge(
        controlFrames.receiveAsFlow().map {
            accept(core, it)
            NodeInbound(NodeLane.CONTROL, it)
        },
        pushFrames.receiveAsFlow().map { NodeInbound(NodeLane.PUSH, it) },
    )

    override val closure: StateFlow<NodeLinkClosure?> get() = core.closure

    override suspend fun sendControl(frame: NodeFrame) = core.writeTo(controlLock, permanent = true) {
        if (frame.type == "auth") offer(core, frame)
        IrohFrameCodec.writeLogical(controlSend, frame.encode(), true, core.sendGzip, frame.type.orEmpty())
    }

    override suspend fun openCall(request: NodeFrame): NodeCallLane {
        if (core.closure.value != null) throw core.closed()
        val stream = try {
            connection.openBi()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw core.closed()
        }
        val lane = IrohCallLane(core, stream, frameParts = { true }, maxReassembledBytes = { MAX_REASSEMBLED_BYTES })
        return openShellCall(lane, lane.reader, request)
    }

    override suspend fun close(closure: NodeLinkClosure) = core.close(closure)

    companion object {
        private const val MAX_REASSEMBLED_BYTES = IrohFrameCodec.DEFAULT_MAX_REASSEMBLED_BYTES

        private fun NodeFrame.offersGzip() =
            (json["capabilities"] as? JsonArray)?.contains(JsonPrimitive(IrohFrameCodec.GZIP_CAPABILITY)) == true

        /** Arm every reader before writing auth; control and push readers run independently. */
        internal fun offer(core: IrohLinkCore, frame: NodeFrame) {
            core.sendGzip = false
            core.receiveGzip = frame.offersGzip()
        }

        /** Only a successful reply with the matching offer enables compressed writes. */
        internal fun accept(core: IrohLinkCore, frame: NodeFrame) {
            if (frame.type == "auth_response" && frame.json["success"] == JsonPrimitive(true)) {
                core.sendGzip = core.receiveGzip && frame.offersGzip()
            }
        }

        /** Opens the control and push lanes on [connection] and starts reading them. Sends no frame. */
        suspend fun open(connection: Connection, scope: CoroutineScope): IrohNodeLink {
            val control = connection.openBi()
            val push = connection.openBi()
            push.send().finish()
            return IrohNodeLink(connection, IrohLinkCore(connection, scope), control, push)
        }
    }
}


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

internal suspend fun withDeviceEndpoint(
    address: DeviceDial, exchange: suspend (Endpoint, EndpointAddr) -> String,
): String {
    val remote = runCatching {
        IrohAppServerTransportAdapter.parseIrohAddress(IrohChannelTransport.normalizeIrohAddress(address.ticket))
    }.getOrElse { error ->
        if (error !is Exception) throw error
        return "CONFLICT"
    }
    val endpoint = try {
        Endpoint.bind(EndpointOptions(relayMode = RelayMode.defaultMode(), secretKey = address.key))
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

private class IrohDeviceProtocols(private val endpoint: Endpoint, private val remote: EndpointAddr) : DeviceProtocols {
    override suspend fun join(protocol: DeviceProtocol, use: suspend (DeviceJoinChannel) -> String) =
        dialIrohDeviceJoin(endpoint, remote, protocol.value, use)

    override suspend fun holder(serve: suspend (HolderLink) -> Unit) = dialIrohHolderLink(endpoint, remote, serve)
}

internal object IrohDeviceCarrier : DeviceCarrier<IrohNodeProtocolHandler> {
    override suspend fun dial(address: DeviceDial, use: suspend (DeviceProtocols) -> String): String =
        withDeviceEndpoint(address) { endpoint, remote -> use(IrohDeviceProtocols(endpoint, remote)) }

    override fun joinHandler(protocol: DeviceProtocol, opensStream: Boolean, authorized: (String) -> Boolean,
        exchange: suspend (DeviceJoinChannel) -> String) =
        irohDeviceJoinHandler(protocol.value, opensStream, authorized, exchange)

    override fun holderHandler(authorized: (String) -> Boolean, serve: suspend (HolderLink) -> Unit) =
        irohHolderHandler(authorized, serve)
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
    override fun selectedPath() = connection.selectedDevicePath()

    override suspend fun <T> turn(exchange: suspend (DeviceJoinChannel) -> T): T =
        withStream(HOLDER_TURNS, opensStream, exchange)


    override suspend fun <T> records(exchange: suspend (DeviceJoinChannel) -> T): T =
        withStream(HOLDER_RECORDS, !opensStream, exchange)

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
