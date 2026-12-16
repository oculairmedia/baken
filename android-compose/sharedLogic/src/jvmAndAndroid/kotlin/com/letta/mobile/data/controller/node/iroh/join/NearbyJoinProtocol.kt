package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.controller.node.iroh.IrohNodeProtocolHandler
import com.letta.mobile.data.pairing.join.JoinChannel
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.NearbyJoinWire
import com.letta.mobile.data.transport.identity.TransportPeerId
import computer.iroh.Connection
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Accepts one requester-initiated nearby join request on an explicitly registered pairing host. */
internal class NearbyJoinProtocol(
    internal val coordinator: NearbyJoinCoordinator,
    private val hostId: () -> JoinNodeId,
    private val requestTimeout: Duration = REQUEST_TIMEOUT,
    private val acceptedChannel: suspend (Connection) -> JoinChannel = IrohJoinChannel::accepted,
) : IrohNodeProtocolHandler {
    override val alpn: ByteArray = NearbyJoinWire.PROTOCOL.encodeToByteArray()

    // The requester's authenticated transport identity is checked again against the signed wire identity.
    override fun authorize(remoteEndpointId: TransportPeerId): Boolean = JoinNodeId.parse(remoteEndpointId.value) != null

    override suspend fun accept(connection: Connection, remoteEndpointId: TransportPeerId) {
        val channel = runCatching { withTimeout(requestTimeout) { acceptedChannel(connection) } }.getOrElse {
            runCatching { connection.close(REFUSED_CODE, "invalid join stream".encodeToByteArray()) }
            return
        }
        handle(channel, remoteEndpointId)
    }

    internal suspend fun handle(channel: JoinChannel, remoteEndpointId: TransportPeerId) {
        var retained = false
        try {
            withTimeout(requestTimeout) {
                val transportRequester = JoinNodeId.parse(remoteEndpointId.value)
                    ?: error("join peer has no node id")
                check(channel.remote == transportRequester) { "join transport identity mismatch" }
                val wire = channel.receive()?.let(NearbyJoinWire::decodeRequest)
                    ?: error("invalid nearby join request")
                check(wire.requester == transportRequester) { "join requester identity mismatch" }
                check(wire.host == hostId()) { "nearby join addressed to another host" }

                val acknowledgement = checkNotNull(
                    NearbyJoinWire.encodeAcknowledgement(NearbyJoinWire.Acknowledgement(wire.requestId)),
                )
                val ordered = AcknowledgedChannel(channel)
                coordinator.enqueue(wire.toQueueRequest(), ordered)
                retained = true
                runCatching { ordered.acknowledge(acknowledgement) }.onFailure { error ->
                    withContext(NonCancellable) { coordinator.cancelRequester(NearbyRequestId(wire.requestId), wire.requester) }
                    throw error
                }
            }
        } finally {
            if (!retained) withContext(NonCancellable) { channel.close() }
        }
    }

    private fun NearbyJoinWire.Request.toQueueRequest() = NearbyJoinQueue.Request(
        requestId = NearbyRequestId(requestId),
        requester = requester,
        selectedHost = host,
        nonce = nonce.text,
        createdAtSec = createdAtSec,
        expiresAtSec = expiresAtSec,
        displayName = displayName,
        requestedAccess = requestedAccess,
    )

    internal companion object {
        val REQUEST_TIMEOUT: Duration = 10.seconds
        private const val REFUSED_CODE = 4400L
    }
}

/** A claim may race enqueue; never send welcome until the acknowledgement has been written. */
private class AcknowledgedChannel(private val delegate: JoinChannel) : JoinChannel by delegate {
    private val acknowledged = CompletableDeferred<Boolean>()

    suspend fun acknowledge(frame: String) {
        try {
            delegate.send(frame)
            acknowledged.complete(true)
        } finally {
            acknowledged.complete(false)
        }
    }

    override suspend fun send(frame: String) {
        check(acknowledged.await()) { "Join acknowledgement failed" }
        delegate.send(frame)
    }
}
