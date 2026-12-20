package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.model.IrohServerAddress
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import ca.oculair.baken.util.runCatchingCancellable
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
     * Confirm an independent candidate, then ask the original source once more on its pinned handle.
     * The last read catches a changed source or lost grant during the candidate read. It cannot make
     * two hosts atomic. A failed check ends this lookup without redial, retry or a cached result.
     */
    suspend fun verifiedHolder(
        agent: AgentId,
        candidate: PairedPlacementSession,
        offered: ControlEpoch? = null,
        servingCore: String? = null,
    ): PairedPlacementSession? {
        if (agent.value.isBlank() || !independentOf(candidate)) return null
        val source = readWhileCurrent(agent, candidate) ?: return null
        val expected = source.redirectedEpoch(agent) ?: return null
        return candidate.takeIf {
            source.matchesOffer(expected, offered, servingCore) &&
                it.readWhileCurrent(agent, this)?.confirmsHolder(agent, expected) == true &&
                readWhileCurrent(agent, it)?.reaffirmsRedirect(agent, source) == true
        }
    }

    private fun PlacementResponse.matchesOffer(expected: ControlEpoch, offered: ControlEpoch?, servingCore: String?): Boolean =
        (offered == null || expected == offered) && (servingCore == null || nodeId == servingCore)

    private fun independentOf(other: PairedPlacementSession): Boolean =
        endpoint != other.endpoint && transport !== other.transport && handle !== other.handle

    private suspend fun readWhileCurrent(agent: AgentId, other: PairedPlacementSession): PlacementResponse? {
        if (!bothCurrent(other)) return null
        return placement(agent)?.takeIf { bothCurrent(other) }
    }

    private suspend fun bothCurrent(other: PairedPlacementSession): Boolean {
        if (!ownsReadyHandle() || !other.ownsReadyHandle()) return false
        return stillBound() && other.stillBound()
    }

    internal fun owns(candidate: IrohConnectionHandle): Boolean = handle === candidate

    /** A reconnect can reuse the endpoint, session label and even the transport. */
    suspend fun isCurrent(): Boolean = ownsReadyHandle() && stillBound()

    private suspend fun ownsReadyHandle(): Boolean = transport.readyHandle.first() === handle

    private fun stillBound(): Boolean =
        handle.isConnectionAlive && transport.frameCollectorConnectionGeneration == generation &&
            transport.hostNodeId == endpoint.value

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
