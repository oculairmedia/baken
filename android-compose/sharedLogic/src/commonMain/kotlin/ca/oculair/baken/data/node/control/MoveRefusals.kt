package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.node.core.CoreNodeId

/** The P-31 refusal code indicating the target lacks a model profile binding for this agent. */
const val MISSING_PROFILES_CODE = "missing_profiles"

/**
 * The moves targets refused, each kept on its own row only while the scope it was refused under holds (MT-6): the
 * same placement epoch, the same membership heads and the same holder-seen presence of that member. Any change lifts
 * it, so a fixed binding or a reconnect offers the move again without a timer.
 *
 * @property last the code of the latest refusal, shown as the picker's failure until the next choice.
 */
class MoveRefusals internal constructor(
    private val byNode: Map<CoreNodeId, Pair<MoveScope, String>>,
    val last: String?,
) {
    constructor() : this(emptyMap(), null)

    /** The block on [node]'s Move now while its refusal still holds under [scope]. */
    internal fun blockFor(node: CoreNodeId, scope: MoveScope): ExecutionBlock? =
        ExecutionBlock.MOVE_REFUSED.takeIf { byNode[node]?.first == scope }

    /** The refusal code for [node] while its refusal still holds under [scope], or null. */
    internal fun codeFor(node: CoreNodeId, scope: MoveScope): String? =
        byNode[node]?.takeIf { it.first == scope }?.second

    /** These refusals plus [code] for [node] under [scope]; a holder-side code ([sticks] false) blocks no row. */
    internal fun with(node: CoreNodeId, scope: MoveScope?, code: String): MoveRefusals {
        val kept = scope?.takeIf { sticks(code) }?.let { byNode + (node to (it to code)) } ?: byNode
        return MoveRefusals(kept, code)
    }

    /** These refusals without any sticky entry for [node], and with [last] cleared. */
    internal fun without(node: CoreNodeId): MoveRefusals = MoveRefusals(byNode - node, null)

    /** The same refusals with no failure shown; the next choice clears [last]. */
    internal fun cleared(): MoveRefusals = MoveRefusals(byNode, null)

    /**
     * These refusals without any whose scope no longer holds under [targets] (MT-6): a change clears a refusal for
     * good, so a later return to the old epoch, heads or presence does not bring it back. A null [targets] is an
     * unknown answer (for example a failed placement read), not a changed scope, so it keeps every refusal. Returns
     * this when nothing changed.
     */
    internal fun pruned(targets: MoveTargets?): MoveRefusals {
        if (targets == null) return this
        val kept = byNode.filter { (node, entry) -> targets.scope(node) == entry.first }
        return if (kept.size == byNode.size) this else MoveRefusals(kept, last)
    }
}

/** Holder-side refusals say nothing about the target, so they never block its row. */
private fun sticks(code: String): Boolean = code !in HOLDER_SIDE

private val HOLDER_SIDE = setOf("busy", "not_holder", "bad_epoch", "same_node", "holder_offline", "unknown")

/** The plain words for a move refusal code (move-check-v1 NC-4, NC-5); an unknown code still reads as a refusal. */
internal fun refusalText(code: String): String = REFUSAL_TEXT[code] ?: "That device refused the move"

private val REFUSAL_TEXT = mapOf(
    "not_eligible" to "That device can't run agents in this constellation",
    "target_ineligible" to "That device can't run agents in this constellation",
    "store_format" to "That device stores agents in a different format",
    "runtime_parity" to "That device runs a different letta-code version",
    "holder_offline" to "The device running this agent is not reachable. Reconnect it and try again.",
    "unknown" to "The move timed out. Refresh to see where the agent is running before trying again.",
    "missing_profiles" to "That device has no model set up for this agent",
    "h1_violations" to "This agent has files that can't be moved yet",
    "path_conflicts" to "Another agent's files are in the way on that device",
    "no_replica" to "That device has no copy of this agent yet",
    "bad_epoch" to "The agent moved in the meantime. Try again",
    "busy" to "A move of this agent is already running",
    "not_holder" to "This device no longer runs the agent",
)
