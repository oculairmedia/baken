package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.CoreNodeId

/** An agent a member holds, by the catalog directory's id and name (held-agents-v1 HA-1, HA-4). */
data class HeldAgent(val id: String, val name: String)

/** One row of the core's held-agents view: an agent and the member that holds it, or null while nothing verified names one. */
internal data class AgentHolding(val agent: HeldAgent, val holder: CoreNodeId?)

/**
 * The agents each node holds (held-agents-v1 HA-11): every agent with a holder under that holder,
 * ordered by name and then id. An agent with no holder is under nobody; a holder that is no member
 * keeps its entry, and the roster simply never asks for it.
 */
internal fun heldByNode(holdings: List<AgentHolding>): Map<CoreNodeId, List<HeldAgent>> =
    holdings
        .mapNotNull { holding -> holding.holder?.let { it to holding.agent } }
        .groupBy(keySelector = { it.first }, valueTransform = { it.second })
        .mapValues { (_, agents) -> agents.sortedWith(compareBy(HeldAgent::name, HeldAgent::id)) }

/** How many of a member's held agents its row names before the rest fold behind a "more" chip (HA-12). */
internal const val HELD_AGENTS_SHOWN = 3
