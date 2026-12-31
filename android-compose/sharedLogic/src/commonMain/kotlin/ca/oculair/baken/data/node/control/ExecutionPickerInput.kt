package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.membership.ConstellationMember
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.MemberPresence
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.data.node.placement.AgentPlacement

/**
 * Everything the picker reads, as plain data from the flows the host already holds.
 *
 * @property roster the roster the core node holds; null until it is read.
 * @property placement where the agent lives by the core's log; null when the core keeps none.
 * @property moveTargets the holder's `node.move.targets` answer (who it could move the agent to, and whether it is in
 *   contact with each); null when this node is not the holder or has not read it. Reachability of a remote member comes
 *   only from here (presence as the holder sees it, presence-v1 PR-1), never from a teleport probe.
 * @property canMove whether the host bound a way to start a move from this device.
 * @property placementUnknown whether the core could not answer where the agent lives; [placement] is then meaningless
 *   and no move is offered. A core that keeps no placement is [placement] null with this false.
 * @property executionUnavailable whether an authenticated remote host answered `node.info` without an execution-core
 *   binding. This is a known unavailable capability, not a failed placement read, so it offers no retry or targets.
 * @property returnUnavailable read-only reason why the current holder cannot return the agent.
 * @property canRunNextTurn whether the host bound a way to run one turn on a node that does not hold the agent.
 *   No such seam exists yet (see [ExecutionBlock.TURN_ROUTING_MISSING]), so hosts pass false.
 */
data class ExecutionPickerInput(
    val agent: AgentId,
    val roster: ConstellationRoster?,
    val placement: AgentPlacement?,
    val moveTargets: MoveTargets? = null,
    val canMove: Boolean = false,
    val canRunNextTurn: Boolean = false,
    val placementUnknown: Boolean = false,
    val executionUnavailable: Boolean = false,
    val returnUnavailable: String? = null,
)

/**
 * The picker for this input: this device and the constellation's nodes with what each can do, from the roster, the
 * placement and the holder's move targets alone. [failure] is why the last action did not start; [refusals] are the
 * moves a target refused, each kept on its row while the scope it was refused under holds (MT-6).
 */
fun ExecutionPickerInput.toState(failure: ExecutionBlock? = null, refusals: MoveRefusals = MoveRefusals()): ExecutionPickerState {
    if (executionUnavailable) {
        return ExecutionPickerState(
            agent, loading = false, moving = false, targets = emptyList(), failure = failure, executionUnavailable = true,
        )
    }
    val roster = roster ?: return ExecutionPickerState(agent, loading = true, moving = false, targets = emptyList(), failure = failure)
    val evaluation = Evaluation(this, roster, refusals)
    return ExecutionPickerState(
        agent, loading = false, moving = evaluation.moving, targets = evaluation.targets(), failure = failure,
        placementUnknown = placementUnknown, executionUnavailable = executionUnavailable,
        refusal = refusals.last?.let(::refusalText) ?: returnUnavailable,
    )
}

private const val ACTIVE = "active"
private const val MOVING = "moving"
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

private class Evaluation(
    private val input: ExecutionPickerInput,
    private val roster: ConstellationRoster,
    private val refusals: MoveRefusals,
) {
    private val placement = input.placement.takeUnless { input.placementUnknown }
    val moving: Boolean = placement?.state == MOVING

    /** The node that holds the agent now. While a move is running the holder is not certain, so there is none. */
    private val holder: String? = placement?.takeIf { it.state == ACTIVE }?.holderNodeId

    fun targets(): List<ExecutionTarget> {
        val used = mutableSetOf<String>()
        return roster.members.filter(::listed).distinctBy { it.id }.sortedBy { it.id.hex }.map(::target).map { target ->
            val base = target.name.trim().ifEmpty { "Device" }
            val label = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base ($it)" }
                .first { used.add(it.lowercase()) }
            target.copy(name = label)
        }.sortedWith(ORDER)
    }

    /**
     * Only a member that can take an agent over is a target: it runs agents (`node.execute`) and stores their logs
     * (`store`, P-30). A browser, a kiosk and a phone that was never opted in are not listed, whatever they are called
     * or what else they hold. A revoked or moved member keeps no capabilities in the core's view, so it is listed with
     * the reason it cannot be used.
     */
    private fun listed(member: ConstellationMember): Boolean {
        if (!NODE_ID.matches(member.id.hex)) return false
        return member.state != MemberState.ACTIVE || member.runsAndStores()
    }

    private fun target(member: ConstellationMember): ExecutionTarget {
        val self = member.id == roster.self
        val unavailable = unavailable(member, self)
        val holds = member.id.hex == holder
        val move = listOfNotNull(
            unavailable, inFlight(), alreadyHere(holds), placementUnknown(), noHolder(), moveUnbound(), notATarget(member, self),
            refused(member),
        )
        val run = listOfNotNull(unavailable, inFlight(), alreadyHere(holds), turnRoutingMissing())
        val refusalCode = refusalCode(member)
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
            refusal = refusalCode?.let(::refusalText),
            refusalCode = refusalCode,
        )
    }

    private fun refusalCode(member: ConstellationMember): String? {
        val targets = input.moveTargets ?: return null
        targets.refusalOf(member.id)?.reason?.let { return it }
        val scope = targets.scope(member.id) ?: return null
        return refusals.codeFor(member.id, scope)
    }

    private fun unavailable(member: ConstellationMember, self: Boolean): ExecutionBlock? = when (member.state) {
        MemberState.REVOKED -> ExecutionBlock.REVOKED
        MemberState.ROTATED -> ExecutionBlock.ROTATED
        MemberState.ACTIVE -> ExecutionBlock.OFFLINE.takeIf { !self && !reachable(member) }
    }

    /**
     * Reachable when the core is in contact with the member now ([MemberPresence.Online]) or, for a node this device
     * moves agents from, when the holder's own move-target answer says so. A member last seen earlier, or with no
     * presence yet ([MemberPresence.Unknown], which is no evidence of being offline), is otherwise not reachable.
     */
    private fun reachable(member: ConstellationMember): Boolean =
        member.presence == MemberPresence.Online || input.moveTargets?.online?.get(member.id) == true

    private fun inFlight(): ExecutionBlock? = ExecutionBlock.MOVING.takeIf { moving }

    private fun alreadyHere(holds: Boolean): ExecutionBlock? = ExecutionBlock.ALREADY_RUNS_HERE.takeIf { holds }

    private fun placementUnknown(): ExecutionBlock? = ExecutionBlock.PLACEMENT_UNKNOWN.takeIf { input.placementUnknown }

    private fun noHolder(): ExecutionBlock? = ExecutionBlock.NO_HOLDER.takeIf { holder == null && !input.placementUnknown }

    private fun moveUnbound(): ExecutionBlock? = ExecutionBlock.MOVE_NOT_BOUND.takeIf { !input.canMove }

    /** A remote member the holder does not list as a move target (MT-3) cannot be moved to. */
    private fun notATarget(member: ConstellationMember, self: Boolean): ExecutionBlock? =
        ExecutionBlock.MOVE_UNSUPPORTED.takeIf { !self && input.moveTargets?.online?.containsKey(member.id) != true }

    /** A refusal stays on its row while the epoch, the heads and that member's online state are as they were (MT-6). */
    /**
     * A refusal from a move the person tried (kept while its scope holds, MT-6), or the target's positive refusal from
     * the holder's move check (MT-5). An unanswered check refuses nothing.
     */
    private fun refused(member: ConstellationMember): ExecutionBlock? {
        val targets = input.moveTargets ?: return null
        if (targets.refusalOf(member.id) != null) return ExecutionBlock.MOVE_REFUSED
        val scope = targets.scope(member.id) ?: return null
        return refusals.blockFor(member.id, scope)
    }

    private fun turnRoutingMissing(): ExecutionBlock? = ExecutionBlock.TURN_ROUTING_MISSING.takeIf { !input.canRunNextTurn }
}
