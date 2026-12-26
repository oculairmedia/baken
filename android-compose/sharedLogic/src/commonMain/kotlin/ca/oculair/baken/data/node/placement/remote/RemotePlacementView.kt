package ca.oculair.baken.data.node.placement.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ModelControlException
import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Read-only host admin RPC method serving placement + target summary for core-less clients (web). */
internal const val NODE_PLACEMENT_VIEW = "node.placement.view"

/** Wire response of [NODE_PLACEMENT_VIEW]. */
@Serializable
data class RemotePlacementViewResponse(
    @SerialName("host_node_id") val hostNodeId: String,
    val placement: RemotePlacementSnapshot? = null,
    val targets: List<RemotePlacementTarget> = emptyList(),
)

/** Host-observed placement and replication state for one agent. */
@Serializable
data class RemotePlacementSnapshot(
    @SerialName("agent_id") val agentId: String,
    @SerialName("holder_node_id") val holderNodeId: String? = null,
    @SerialName("holder_name") val holderName: String? = null,
    @SerialName("holder_online") val holderOnline: Boolean = true,
    @SerialName("holder_last_seen_ms") val holderLastSeenMs: Long? = null,
    val state: String,
    @SerialName("epoch_n") val epochN: Long,
    @SerialName("epoch_claimant") val epochClaimant: String,
    val behind: Long = 0,
)

/** Read-only constellation member summary returned by [NODE_PLACEMENT_VIEW] (no secrets or raw endpoints). */
@Serializable
data class RemotePlacementTarget(
    @SerialName("node_id") val nodeId: String,
    val name: String? = null,
    val online: Boolean = false,
    val eligible: Boolean = true,
    val reason: String? = null,
)

/**
 * Calls [NODE_PLACEMENT_VIEW] over an authenticated [AdminRpcInvoker]. Returns `null` cleanly when the host has no
 * running core (`core_off`), does not implement the method (`Unknown method`), or is disconnected.
 */
class RemotePlacementViewClient(
    private val invoker: AdminRpcInvoker,
    private val json: Json = LettaJson.adminRpc,
) {
    /** Reads the host's placement view for [agent], or null when unavailable. */
    suspend fun read(agent: AgentId): RemotePlacementViewResponse? = try {
        val params = buildJsonObject { put("agent_id", agent.value) }
        val result = invoker.invoke(NODE_PLACEMENT_VIEW, params) ?: return null
        json.decodeFromJsonElement(RemotePlacementViewResponse.serializer(), result)
    } catch (_: ModelControlException) {
        null
    } catch (_: SerializationException) {
        null
    }
}
