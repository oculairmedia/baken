package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.util.runCatchingCancellable
import computer.iroh.Endpoint
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Outcome of a direct agent-to-agent send. Cancellation propagates to the caller. */
sealed interface AgentSendResult {
    /** The peer confirmed application delivery of [msgId]. */
    data class Delivered(val msgId: String) : AgentSendResult
    /**
     * Transport was accepted, but receiver application delivery is not confirmed.
     * [reason] is the receiver's drop reason (for example `target_is_work_lane`), so a
     * misaddressed send fails loudly where the sender can see it.
     */
    data class Accepted(val msgId: String, val toAgentId: String, val reason: String? = null) : AgentSendResult
    /** Local resolution failed or the peer refused the addressed mailbox recipient. */
    data class Unaddressable(val toAgentId: String, val reason: String) : AgentSendResult
    /** Dial/stream/ack failed. */
    data class Failed(val toAgentId: String, val reason: String) : AgentSendResult
}

/**
 * Direct P2P agent-to-agent SEND over Iroh.
 *
 * Resolves the target agent's dialable address via the resolver, dials it
 * on the a2a ALPN, opens a QUIC BiStream, writes the [IrohAgentMessage] envelope,
 * and reads a single ack. QUIC guarantees reliable/ordered delivery — the ack
 * confirms the peer received it; no gap-replay is needed. NO HTTP fallback. Only
 * the SEND path lives here (inbound routing is).
 */
internal class IrohAgentMessageSender(
    private val endpointProvider: () -> Endpoint,
    private val resolver: IrohAgentAddressResolver,
    private val connectTimeoutMs: Long = 15_000,
    private val ackTimeoutMs: Long = 15_000,
) {
    constructor(
        endpoint: Endpoint,
        resolver: IrohAgentAddressResolver,
        connectTimeoutMs: Long = 15_000,
        ackTimeoutMs: Long = 15_000,
    ) : this({ endpoint }, resolver, connectTimeoutMs, ackTimeoutMs)

    suspend fun send(message: IrohAgentMessage): AgentSendResult = sendTo(message, expectedNodeId = null)

    /** Endpoint setup can suspend. Recheck the intended peer before dialing and before writing the envelope. */
    internal suspend fun sendTo(message: IrohAgentMessage, expectedNodeId: HostId?): AgentSendResult {
        val address = when (val resolution = resolver.resolve(message.toAgentId)) {
            is AddressResolution.Found -> resolution.address
            is AddressResolution.Unavailable ->
                return AgentSendResult.Unaddressable(message.toAgentId, resolution.reason)
        }
        if (!address.isRouteFor(AgentId(message.toAgentId), expectedNodeId)) {
            return AgentSendResult.Unaddressable(message.toAgentId, "route_changed")
        }
        return runCatchingCancellable {
            val connection = withTimeoutOrNull(connectTimeoutMs.milliseconds) {
                endpointProvider().connect(address.toEndpointAddr(), IrohAgentMessage.ALPN)
            } ?: return@runCatchingCancellable AgentSendResult.Failed(message.toAgentId, "connect_timeout")
            connection.use { conn ->
                val bi = conn.openBi()
                bi.use { stream ->
                    val sendStream = stream.send()
                    val peer = HostId(IrohDiagnostics.endpointIdHex(conn.remoteId()))
                    routeRefusal(address, peer)?.let { return@runCatchingCancellable it }
                    currentCoroutineContext().ensureActive()
                    IrohFrameCodec.write(sendStream, message.encode())
                    sendStream.finish()
                    val ackWire = withTimeoutOrNull(ackTimeoutMs.milliseconds) {
                        IrohFrameCodec.readOne(stream.recv())
                    } ?: return@runCatchingCancellable AgentSendResult.Failed(message.toAgentId, "no_ack")
                    classifyAck(message, IrohAgentMessageAck.decode(ackWire))
                }
            }
        }.getOrElse { t ->
            AgentSendResult.Failed(message.toAgentId, t.message ?: t::class.simpleName ?: "send_error")
        }
    }

    /** Direct address hints may rotate. The intended recipient and authenticated endpoint must stay the same. */
    internal fun routeRefusal(address: IrohAgentAddress, peer: HostId): AgentSendResult.Unaddressable? {
        val recipient = AgentId(address.agentId)
        val current = resolver.resolve(recipient.value)
        val reason = when {
            peer.value.isBlank() || !address.matchesNode(peer) -> "unexpected_peer"
            current is AddressResolution.Unavailable -> current.reason
            current is AddressResolution.Found && current.address.isRouteFor(recipient, peer) -> return null
            else -> "route_changed"
        }
        return AgentSendResult.Unaddressable(recipient.value, reason)
    }

    private fun IrohAgentAddress.isRouteFor(recipient: AgentId, peer: HostId?): Boolean =
        agentId == recipient.value && matchesNode(peer)

    private fun IrohAgentAddress.matchesNode(host: HostId?): Boolean =
        host == null || nodeIdHex.equals(host.value, ignoreCase = true)

    internal fun classifyAck(
        message: IrohAgentMessage,
        ack: IrohAgentMessageAck,
    ): AgentSendResult = when {
        ack.msgId != message.msgId || !ack.accepted ->
            AgentSendResult.Failed(message.toAgentId, "ack_rejected_or_mismatched")
        ack.applicationDelivered ->
            AgentSendResult.Delivered(message.msgId)
        // The peer deliberately makes inaccessible and unknown recipients indistinguishable.
        ack.reason == "target_not_authorized" ->
            AgentSendResult.Unaddressable(message.toAgentId, ack.reason)
        else ->
            AgentSendResult.Accepted(message.msgId, message.toAgentId, ack.reason)
    }
}
