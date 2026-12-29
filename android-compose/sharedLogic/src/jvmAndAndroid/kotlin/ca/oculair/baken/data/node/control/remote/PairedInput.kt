package ca.oculair.baken.data.node.control.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ControlEpoch
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.MoveTargets
import ca.oculair.baken.data.node.control.MoveTargetsResponse
import ca.oculair.baken.data.node.control.TargetCheck
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberPresence
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.control.ControlGate
import ca.oculair.baken.data.node.control.ControlState
import ca.oculair.baken.data.node.control.PlacementResponse
import ca.oculair.baken.data.node.placement.AgentPlacement

// A remote controller is not a member. No target can be labelled as this device by guessing from its endpoint.
private val viewer = ConstellationRoster("", CoreNodeId(""), emptyList())

internal fun unknown(agent: AgentId) = ExecutionPickerInput(agent, viewer, null, placementUnknown = true)

/** An authenticated host answered node.info but did not report a core binding; never infer a device from that. */
internal fun unavailable(agent: AgentId) = ExecutionPickerInput(agent, viewer, null, executionUnavailable = true)

internal fun inputFor(
    agent: AgentId,
    epoch: ControlEpoch,
    response: MoveTargetsResponse?,
    holderName: String?,
): ExecutionPickerInput {
    check(epoch.n <= Long.MAX_VALUE.toULong())
    val placement = AgentPlacement(agent, epoch.claimant, epoch.n.toLong(), epoch.claimant, "active", null)
    val holder = member(CoreNodeId(epoch.claimant), holderName, response != null)
    val targets = response?.targets.orEmpty().map { member(CoreNodeId(it.nodeId), it.name, it.online) }
    return ExecutionPickerInput(agent, viewer.copy(members = listOf(holder) + targets), placement, response?.offers(), response != null)
}

private fun member(id: CoreNodeId, name: String?, online: Boolean) = ConstellationMember(
    id, name, MemberState.ACTIVE, setOf("node.execute", "store"),
    if (online) MemberPresence.Online else MemberPresence.Unknown,
)

private fun MoveTargetsResponse.offers() = MoveTargets(
    epoch.n.toLong(), epoch.claimant, heads.toSet(),
    targets.associate { CoreNodeId(it.nodeId) to it.online },
    targets.mapNotNull { row -> row.check?.let { CoreNodeId(row.nodeId) to TargetCheck(it.reason, it.detail) } }.toMap(),
)

/** A sealed move can name the target before its epoch opens. Neither node is actionable. */
internal fun PlacementResponse.movingInput(agent: AgentId): ExecutionPickerInput? {
    val row = placement ?: return null
    if (row.state != ControlState.Moving && gate != ControlGate.Moving) return null
    check(row.agentId == agent.value && row.epoch.n <= Long.MAX_VALUE.toULong())
    val pending = AgentPlacement(agent, row.holderNodeId, row.epoch.n.toLong(), row.epoch.claimant, "moving", row.retryAfterMs)
    return ExecutionPickerInput(agent, viewer, pending, canMove = false)
}
