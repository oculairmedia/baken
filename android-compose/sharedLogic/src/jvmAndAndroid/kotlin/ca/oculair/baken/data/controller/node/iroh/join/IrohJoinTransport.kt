package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.pairing.join.JOIN_ALPN
import ca.oculair.baken.data.pairing.join.JOIN_MAX_FRAME_BYTES
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinDialer
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A [JoinChannel] over one Iroh connection on [JOIN_ALPN] and its one bidirectional stream, framed by
 * [IrohFrameCodec] with the join protocol's small frame cap.
 */
internal class IrohJoinChannel(
    private val connection: Connection,
    private val stream: BiStream,
    override val remote: JoinNodeId,
) : JoinChannel {
    private val sending = Mutex()
    private val receiving = Mutex()

    // One decoder for the stream's life: a read can carry several frames, and the ones after the first
    // are kept for the next [receive] rather than dropped with a per-call decoder.
    private val decoder = IrohFrameCodec.Decoder(JOIN_MAX_FRAME_BYTES)
    private val decoded = ArrayDeque<String>()

    override suspend fun send(frame: String) = sending.withLock {
        IrohFrameCodec.write(stream.send(), frame, JOIN_MAX_FRAME_BYTES)
    }

    override suspend fun receive(): String? = receiving.withLock {
        runCatching { nextFrame() }.getOrNull()
    }

    private suspend fun nextFrame(): String? {
        while (decoded.isEmpty()) {
            val chunk = stream.recv().read(READ_CHUNK_BYTES.toUInt())
            if (chunk.isEmpty()) {
                decoder.finish()
                return null
            }
            decoded.addAll(decoder.feed(chunk))
        }
        return decoded.removeFirst()
    }

    override suspend fun close() {
        runCatching { stream.send().finish() }
        runCatching { connection.close(0, CLOSE_REASON) }
    }

    companion object {
        private val CLOSE_REASON = "join closed".encodeToByteArray()
        private const val READ_CHUNK_BYTES = 8192

        /** The channel for an accepted [connection]: waits for the dialler's stream, takes its proven id. */
        suspend fun accepted(connection: Connection): IrohJoinChannel {
            val remote = provenId(connection)
            return IrohJoinChannel(connection, connection.acceptBi(), remote)
        }

        /** The channel for a dialled [connection]: opens the stream; the first [send] makes it visible to the peer. */
        suspend fun dialled(connection: Connection): IrohJoinChannel {
            val remote = provenId(connection)
            return IrohJoinChannel(connection, connection.openBi(), remote)
        }

        private fun provenId(connection: Connection): JoinNodeId =
            checkNotNull(JoinNodeId.parse(IrohDiagnostics.endpointIdHex(connection.remoteId()))) { "join peer has no node id" }
    }
}

/**
 * The host dials a browser by its NodeId alone (the relay finds it; no relay URL is needed in the QR).
 * [connect] is the host endpoint's own dial, so the browser sees the host's stable identity. [addressOf]
 * turns the NodeId into the address dialled; only a test with relays off gives it direct addresses.
 */
internal class IrohJoinDialer(
    private val connect: suspend (EndpointAddr, ByteArray) -> Connection,
    private val timeout: Duration = DIAL_TIMEOUT,
    private val addressOf: (JoinNodeId) -> EndpointAddr = { byNodeIdAlone(it) },
) : JoinDialer {
    override suspend fun dial(browser: JoinNodeId): JoinChannel {
        var opening: Connection? = null
        try {
            val channel = withTimeoutOrNull(timeout) {
                val connection = connect(addressOf(browser), JOIN_ALPN)
                opening = connection
                IrohJoinChannel.dialled(connection)
            } ?: error("Join dial timed out")
            opening = null
            return channel
        } finally {
            opening?.let { connection -> runCatching { connection.close(0, "join dial incomplete".encodeToByteArray()) } }
        }
    }

    companion object {
        val DIAL_TIMEOUT: Duration = 20.seconds

        /** The browser's NodeId with no relay or direct address: the relay resolves it. */
        fun byNodeIdAlone(browser: JoinNodeId): EndpointAddr = EndpointAddr(EndpointId.fromBytes(browser.bytes()), null, emptyList())
    }
}

/**
 * Registers [JOIN_ALPN] on the host endpoint so the host may dial browsers on it. The host never accepts a
 * join: browsers are dialled, they do not dial in, so every inbound join connection is refused.
 */
internal object HostJoinProtocol : IrohNodeProtocolHandler {
    override val alpn: ByteArray = JOIN_ALPN

    override fun authorize(remoteEndpointId: TransportPeerId): Boolean = false

    override suspend fun accept(connection: Connection, remoteEndpointId: TransportPeerId) {
        runCatching { connection.close(REFUSED_CODE, "join is host-initiated".encodeToByteArray()) }
    }

    private const val REFUSED_CODE = 4403L
}
