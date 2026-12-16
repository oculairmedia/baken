package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.HostId
import com.letta.mobile.data.model.IrohServerAddress
import com.letta.mobile.data.transport.iroh.IrohChannelTransport
import com.letta.mobile.data.transport.iroh.IrohConnectionHandle
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * One selected shell endpoint on one authenticated dial. A pairing endpoint and the core
 * it serves have separate keys. Only a successful placement RPC can associate the two.
 */
internal class PairedPlacementSession private constructor(
    val endpoint: HostId,
    private val transport: IrohChannelTransport,
    private val handle: IrohConnectionHandle,
    private val generation: Long,
) {
    /**
     * Confirm the holder against one independently selected session. Neither a refusal nor
     * an unknown holder authorizes dialing another endpoint. No placement is cached.
     */
    suspend fun verifiedHolder(agent: AgentId, candidate: PairedPlacementSession): PairedPlacementSession? {
        if (agent.value.isBlank() || !independentOf(candidate) || !bothCurrent(candidate)) return null
        val expected = placement(agent)?.redirectedEpoch(agent) ?: return null
        if (!bothCurrent(candidate)) return null
        val destination = candidate.placement(agent)
        return candidate.takeIf { destination?.confirmsHolder(agent, expected) == true && bothCurrent(it) }
    }

    private fun independentOf(other: PairedPlacementSession): Boolean =
        endpoint != other.endpoint && transport !== other.transport && handle !== other.handle

    private suspend fun bothCurrent(other: PairedPlacementSession): Boolean = isCurrent() && other.isCurrent()

    /** A reconnect can reuse the endpoint, session label and even the transport. */
    suspend fun isCurrent(): Boolean =
        transport.readyHandle.first() === handle && handle.isConnectionAlive &&
            transport.frameCollectorConnectionGeneration == generation && transport.hostNodeId == endpoint.value

    private suspend fun placement(agent: AgentId): PlacementResponse? = runCatchingCancellable {
        // The channel-wide RPC executor can redial and retry on another handle. This request must not.
        val request = Json.encodeToString(AgentRequest(agent.value))
        val reply = handle.adminRpc("node.placement.get", "", request)
        reply.result?.takeIf { reply.success && reply.error == null && reply.requestId.isNotBlank() }
            ?.let { wire ->
                val decoded = Json.decodeFromJsonElement<PlacementResponse>(wire)
                // The decoder also accepts quoted numeric values. Require the host's typed wire shape.
                decoded.takeIf { Json.encodeToJsonElement(it) == wire }
            }
    }.getOrElse { failure ->
        // A failed stream or malformed response supplies no evidence. Surface fatal errors.
        if (failure !is Exception) throw failure
        null
    }

    companion object {
        /** Capture an existing connection only when the configured and authenticated endpoint agree. */
        suspend fun capture(transport: IrohChannelTransport, endpoint: HostId): PairedPlacementSession? {
            val generation = transport.frameCollectorConnectionGeneration
            val handle = transport.readyHandle.first() ?: return null
            val configured = handle.config.baseShimUrl
            if (!IrohChannelTransport.isIrohUrl(configured)) return null
            if (!endpoint.matches(configured) || !endpoint.matches(handle.ticket)) return null
            return PairedPlacementSession(endpoint, transport, handle, generation).takeIf { it.isCurrent() }
        }

        private fun HostId.matches(address: String): Boolean = try {
            value == IrohServerAddress.parse(address).endpointIdHex
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
