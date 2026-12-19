package ca.oculair.baken.data.node.control

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Shared wire types for move-check-v1. Keep counters unsigned across the Rust boundary. */
@Serializable
internal data class AgentRequest(@SerialName("agent_id") val agentId: String)

@Serializable
internal data class MoveRequest(
    @SerialName("agent_id") val agentId: String,
    @SerialName("target_node_id") val targetNodeId: String,
)

@Serializable
internal data class ControlEpoch(val n: ULong, val claimant: String)

@Serializable
internal data class AdoptResponse(@SerialName("node_id") val nodeId: String, val epoch: ControlEpoch)

@Serializable
internal data class MoveResponse(val epoch: ControlEpoch)

/** A tool call the old holder started and never finished: after a takeover it may run again. */
@Serializable
internal data class ControlUncertainAction(
    @SerialName("idempotency_key") val idempotencyKey: String,
    @SerialName("tool_call_id") val toolCallId: String,
    @SerialName("conversation_id") val conversationId: String,
)

@Serializable
internal data class TakeoverResponse(val epoch: ControlEpoch, val uncertain: List<ControlUncertainAction>)

@Serializable
internal data class ControlError(
    val error: String,
    val reason: String? = null,
    val refusal: String? = null,
    val detail: List<String>? = null,
    val capability: String? = null,
)

internal enum class ControlState {
    Active, Moving, Placeless, SupersededUnknown, Unknown,
}

internal enum class ControlGate {
    Ungoverned, Active, Moving, NotHolder, Placeless, SupersededUnknown, Unknown,
}

/** Preserve unknown wire names on round-trip without treating them as permission to execute. */
@Serializable
internal data class ControlPlacement(
    @SerialName("agent_id") val agentId: String,
    @SerialName("holder_node_id") val holderNodeId: String?,
    val epoch: ControlEpoch,
    @SerialName("state") private val stateName: String,
    @SerialName("retry_after_ms") val retryAfterMs: Long? = null,
) {
    val state: ControlState
        get() = when (stateName) {
            "active" -> ControlState.Active
            "moving" -> ControlState.Moving
            "placeless" -> ControlState.Placeless
            "superseded_unknown" -> ControlState.SupersededUnknown
            else -> ControlState.Unknown
        }
}

@Serializable
internal data class PlacementResponse(
    val placement: ControlPlacement?,
    @SerialName("gate") private val gateName: String,
    @SerialName("node_id") val nodeId: String,
) {
    val gate: ControlGate
        get() = when (gateName) {
            "ungoverned" -> ControlGate.Ungoverned
            "active" -> ControlGate.Active
            "moving" -> ControlGate.Moving
            "not_holder" -> ControlGate.NotHolder
            "placeless" -> ControlGate.Placeless
            "superseded_unknown" -> ControlGate.SupersededUnknown
            else -> ControlGate.Unknown
        }
}

@Serializable
internal data class MoveTargetRow(
    @SerialName("node_id") val nodeId: String,
    val name: String?,
    val online: Boolean,
    /** The member's answer to the read-only move check (placement-v1 A2, MT-5), or null when it did not answer. */
    val check: MoveTargetCheck?,
)

/** A member's move-check answer on the wire: `reason` is a P-31 code, or null when it would prepare (MT-5). */
@Serializable
internal data class MoveTargetCheck(val reason: String?, val detail: List<String>)

@Serializable
internal data class MoveTargetsResponse(val epoch: ControlEpoch, val heads: List<String>, val targets: List<MoveTargetRow>)
