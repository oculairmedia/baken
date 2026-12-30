package ca.oculair.baken.data.node.placement

import ca.oculair.baken.data.model.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Where an agent lives by this node's copy of its log: placement-v1 P-63's placement object.
 *
 * @property agentId the agent.
 * @property holderNodeId the node that holds the agent, hex; null when nobody holds it.
 * @property epochN the canonical epoch's number.
 * @property epochClaimant the canonical epoch's claimant, hex.
 * @property state `active`, `moving`, `placeless` or `superseded_unknown`.
 * @property retryAfterMs how long a client waits before it sends again; present only with `moving`.
 */
data class AgentPlacement(
    val agentId: AgentId,
    val holderNodeId: String?,
    val epochN: Long,
    val epochClaimant: String,
    val state: String,
    val retryAfterMs: Long?,
)

/** What the placement gate says about an `input` for one agent (node-protocol-v1 N-4.6a). */
sealed interface InputAdmission {
    /** The input may start a turn: this node holds the agent, or the core keeps no placement for it. */
    data object Admit : InputAdmission

    /**
     * No turn starts: another node holds the agent, nobody does, or this node is moving it.
     *
     * @property placement where the agent lives, with the holder to send the input to.
     */
    data class Refused(val placement: AgentPlacement) : InputAdmission

    /** No turn starts: the core could not answer, so the client sends again after a while. */
    data object Unavailable : InputAdmission
}

/**
 * The gate a node reads before it admits an `input` (node-protocol-v1 N-4.6a): the Rust core's placement of the agent
 * and this node's input gate for it. The node's answer is the only gate; no client keeps a lock of its own.
 */
fun interface AgentPlacementGate {
    /** Whether an `input` for [agent] may start a turn on this node now. */
    suspend fun admission(agent: AgentId): InputAdmission

    companion object {
        /** A node that runs no core admits every input. */
        val Open: AgentPlacementGate = AgentPlacementGate { InputAdmission.Admit }

        /** How long a client waits before it sends an input again after `moving` or `placement_unavailable`. */
        const val RETRY_AFTER_MS: Long = 2_000

        /** The `error` of the refusal sent when the core could not answer. */
        const val UNAVAILABLE: String = "placement_unavailable"
    }
}

/**
 * The fields an `input_accepted` refusal carries beside `type`, `request_id`, `runtime` and `accepted`
 * (node-protocol-v1 N-4.6a): placement-v1 P-63's refusal, or `placement_unavailable` with a retry hint. Null when the
 * input is admitted.
 */
fun InputAdmission.refusalFields(): JsonObject? = when (this) {
    InputAdmission.Admit -> null
    is InputAdmission.Refused -> buildJsonObject {
        put("error", placement.holderError())
        put("placement", placement.toJson())
    }
    InputAdmission.Unavailable -> buildJsonObject {
        put("error", AgentPlacementGate.UNAVAILABLE)
        put("retry_after_ms", AgentPlacementGate.RETRY_AFTER_MS)
    }
}

/**
 * Manual jobs and mailbox acknowledgements carry a single error string. Reuse the input
 * decision, including its holder hint, without exposing an exception or its contents.
 * A node without placement has no extra owner lookup on these routes.
 */
internal fun AgentPlacementGate.dispatchCheck(): (suspend (AgentId) -> String?)? {
    if (this === AgentPlacementGate.Open) return null
    return { agent ->
        try {
            val decision = admission(agent)
            when (decision) {
                InputAdmission.Admit -> null
                InputAdmission.Unavailable -> AgentPlacementGate.UNAVAILABLE
                is InputAdmission.Refused -> decision.placement.holderError()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AgentPlacementGate.UNAVAILABLE
        }
    }
}

private fun AgentPlacement.holderError() = "not_holder: agent lives on ${holderNodeId ?: "none"}"

/**
 * This gate as the turn path reads it: for an input to an agent, the fields of its `input_accepted` refusal
 * ([refusalFields]), or null to admit it.
 */
internal fun AgentPlacementGate.refusals(): suspend (AgentId) -> JsonObject? = { agent -> admission(agent).refusalFields() }

/** placement-v1 P-63's placement object; `retry_after_ms` only when it has one. */
internal fun AgentPlacement.toJson(): JsonObject = buildJsonObject {
    put("agent_id", agentId.value)
    put("holder_node_id", holderNodeId)
    putJsonObject("epoch") {
        put("n", epochN)
        put("claimant", epochClaimant)
    }
    put("state", state)
    retryAfterMs?.let { put("retry_after_ms", it) }
}

/** RH-3: only legacy input can be ungoverned. M2 requires a live placement for this exact agent. */
internal fun decidePlacement(
    gate: String?,
    placement: AgentPlacement?,
    managedAgent: AgentId? = null,
): InputAdmission = when {
    managedAgent != null && placement?.agentId != managedAgent -> InputAdmission.Unavailable
    gate == null && placement == null -> InputAdmission.Admit
    placement == null -> InputAdmission.Unavailable
    gate == "active" && (managedAgent == null || placement.state == "active") -> InputAdmission.Admit
    else -> InputAdmission.Refused(placement)
}
