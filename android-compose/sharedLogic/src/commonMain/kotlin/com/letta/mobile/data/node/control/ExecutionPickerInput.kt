package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeId
import com.letta.mobile.data.node.membership.ConstellationMember
import com.letta.mobile.data.node.membership.ConstellationRoster
import com.letta.mobile.data.node.membership.MemberPresence
import com.letta.mobile.data.node.membership.MemberState
import com.letta.mobile.data.node.placement.AgentPlacement

/**
 * Everything the picker reads, as plain data from the flows the host already holds.
 *
 * @property roster the roster the core node holds; null until it is read.
 * @property placement where the agent lives by the core's log; null when the core keeps none.
 * @property probes the teleport probe answer of each member as the holder saw it; a member missing here has no
 *   confirmed authenticated session, so it reads as not reachable unless the roster says the core is in contact with it now.
 * @property canMove whether the host bound a way to start a move from this device.
 * @property placementUnknown whether the core could not answer where the agent lives; [placement] is then meaningless
 *   and no move is offered. A core that keeps no placement is [placement] null with this false.
 * @property canRunNextTurn whether the host bound a way to run one turn on a node that does not hold the agent.
 *   No such seam exists yet (see [ExecutionBlock.TURN_ROUTING_MISSING]), so hosts pass false.
 */
data class ExecutionPickerInput(
    val agent: AgentId,
    val roster: ConstellationRoster?,
    val placement: AgentPlacement?,
    val probes: Map<CoreNodeId, ExecutionProbe> = emptyMap(),
    val canMove: Boolean = false,
    val canRunNextTurn: Boolean = false,
    val placementUnknown: Boolean = false,
)

/**
 * The picker for this input: this device and the constellation's nodes with what each can do, from the roster, the
 * placement and the probe answers alone. [failure] is why the last action did not start.
 */
fun ExecutionPickerInput.toState(failure: ExecutionBlock? = null): ExecutionPickerState {
    val roster = roster ?: return ExecutionPickerState(agent, loading = true, moving = false, targets = emptyList(), failure = failure)
    val evaluation = Evaluation(this, roster)
    return ExecutionPickerState(
        agent, loading = false, moving = evaluation.moving, targets = evaluation.targets(), failure = failure,
        placementUnknown = placementUnknown,
    )
}

private const val ACTIVE = "active"
private const val MOVING = "moving"
private const val EXECUTE = "node.execute"
private const val SHORT_ID = 8
private val NODE_ID = Regex("[0-9a-f]{64}")

/** The order of the list: the executor, then this device, then usable nodes, then the rest, each by name. */
private val ORDER = compareBy<ExecutionTarget>(
    { !it.isCurrentExecutor },
    { !it.isThisDevice },
    { !it.available },
    { it.name.lowercase() },
    { it.node.hex },
)

private class Evaluation(private val input: ExecutionPickerInput, private val roster: ConstellationRoster) {
    private val placement = input.placement.takeUnless { input.placementUnknown }
    val moving: Boolean = placement?.state == MOVING

    /** The node that holds the agent now. While a move is running the holder is not certain, so there is none. */
    private val holder: String? = placement?.takeIf { it.state == ACTIVE }?.holderNodeId

    fun targets(): List<ExecutionTarget> = roster.members.filter(::listed).map(::target).sortedWith(ORDER)

    /**
     * Only a member the core lets run agents is a target. A browser, a kiosk and a phone that was never opted in hold no
     * `node.execute`, so none is listed, whatever it is called or what else it holds. A revoked or moved member keeps no
     * capabilities in the core's view, so it is listed with the reason it cannot be used.
     */
    private fun listed(member: ConstellationMember): Boolean {
        if (!NODE_ID.matches(member.id.hex)) return false
        return member.state != MemberState.ACTIVE || EXECUTE in member.capabilities
    }

    private fun target(member: ConstellationMember): ExecutionTarget {
        val self = member.id == roster.self
        val unavailable = unavailable(member, self)
        val holds = member.id.hex == holder
        val move = listOfNotNull(
            unavailable, inFlight(), alreadyHere(holds), placementUnknown(), noHolder(), moveUnbound(), moveUnsupported(member, self),
        )
        val run = listOfNotNull(unavailable, inFlight(), alreadyHere(holds), turnRoutingMissing())
        return ExecutionTarget(
            node = member.id,
            name = member.name ?: "Device ${member.id.hex.take(SHORT_ID)}",
            isThisDevice = self,
            isCurrentExecutor = holds,
            unavailable = unavailable,
            actions = listOf(
                ExecutionActionState(ExecutionAction.RUN_NEXT_TURN, run.firstOrNull()),
                ExecutionActionState(ExecutionAction.MOVE_NOW, move.firstOrNull()),
            ),
        )
    }

    private fun unavailable(member: ConstellationMember, self: Boolean): ExecutionBlock? = when (member.state) {
        MemberState.REVOKED -> ExecutionBlock.REVOKED
        MemberState.ROTATED -> ExecutionBlock.ROTATED
        MemberState.ACTIVE -> ExecutionBlock.OFFLINE.takeIf { !self && !reachable(member) }
    }

    /**
     * Reachable when the core is in contact with the member now ([MemberPresence.Online]) or a probe confirmed an
     * authenticated session. A member last seen earlier, or with no presence yet ([MemberPresence.Unknown], which is
     * no evidence of being offline), is reachable only by the probe.
     */
    private fun reachable(member: ConstellationMember): Boolean =
        member.presence == MemberPresence.Online || input.probes[member.id]?.reachable == true

    private fun inFlight(): ExecutionBlock? = ExecutionBlock.MOVING.takeIf { moving }

    private fun alreadyHere(holds: Boolean): ExecutionBlock? = ExecutionBlock.ALREADY_RUNS_HERE.takeIf { holds }

    private fun placementUnknown(): ExecutionBlock? = ExecutionBlock.PLACEMENT_UNKNOWN.takeIf { input.placementUnknown }

    private fun noHolder(): ExecutionBlock? = ExecutionBlock.NO_HOLDER.takeIf { holder == null && !input.placementUnknown }

    private fun moveUnbound(): ExecutionBlock? = ExecutionBlock.MOVE_NOT_BOUND.takeIf { !input.canMove }

    private fun moveUnsupported(member: ConstellationMember, self: Boolean): ExecutionBlock? =
        ExecutionBlock.MOVE_UNSUPPORTED.takeIf { !self && input.probes[member.id]?.moveSupported != true }

    private fun turnRoutingMissing(): ExecutionBlock? = ExecutionBlock.TURN_ROUTING_MISSING.takeIf { !input.canRunNextTurn }
}
