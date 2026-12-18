package com.letta.mobile.data.node.control

import com.letta.mobile.data.node.core.CoreNodeId
import com.letta.mobile.data.node.membership.ConstellationMember
import com.letta.mobile.data.node.membership.ConstellationRoster
import com.letta.mobile.data.node.membership.MemberPresence
import com.letta.mobile.data.node.membership.MemberState
import com.letta.mobile.data.node.placement.AgentPlacement

/**
 * What the holder of an agent answers to `node.move.targets` (docs/reference/contracts/node.move.targets/targets-v1.md):
 * the members it could move the agent to now, each with whether the holder itself is in contact with it. Nothing here
 * comes from a teleport probe, and nothing asks a member anything.
 *
 * @property epochN the placement epoch the answer was read under (MT-6).
 * @property epochClaimant the claimant of that epoch, the holder.
 * @property heads the membership view's heads the answer was read under (MT-6).
 * @property online each eligible member (active, with `node.execute` and `store`, not the holder) and whether the
 *   holder runs a session with it now (MT-3, MT-4).
 * @property checks each member's answer to the read-only move check (placement-v1 A2, MT-5); a member missing here, or
 *   one that did not answer, is unconfirmed and still offered.
 */
data class MoveTargets(
    val epochN: Long,
    val epochClaimant: String,
    val heads: Set<String>,
    val online: Map<CoreNodeId, Boolean>,
    val checks: Map<CoreNodeId, TargetCheck> = emptyMap(),
) {
    /** The member's positive refusal from the move check, or null when it accepted or did not answer (MT-5). */
    internal fun refusalOf(node: CoreNodeId): TargetCheck? = checks[node]?.takeIf { it.reason != null }

    /** What must not change between the two reads of one node.move.targets request (MT-7): all but presence. */
    internal fun scopeOfRequest(): MoveTargets = copy(online = online.mapValues { false }, checks = emptyMap())

    /** The scope a refusal of a move to [node] holds for; null when [node] is not a target. */
    internal fun scope(node: CoreNodeId): MoveScope? = online[node]?.let { MoveScope(epochN, epochClaimant, heads, it) }

    companion object {
        /**
         * The answer of the node [roster] calls `self` for [placement] and membership [heads], or null when that node
         * is not the agent's active holder (MT-1). The roster's presence is the holder's own (presence-v1 PR-1).
         */
        fun of(roster: ConstellationRoster, heads: Collection<String>, placement: AgentPlacement?): MoveTargets? {
            val held = placement?.takeIf { it.isActiveHolder(roster.self) } ?: return null
            val online = roster.moveEligible().associate { it.id to (it.presence == MemberPresence.Online) }
            return MoveTargets(held.epochN, held.epochClaimant, heads.toSet(), online)
        }
    }
}

/**
 * A member's answer to the read-only move check (placement-v1 A2): [reason] is its first P-31 refusal code, or null
 * when it would accept a prepare; [detail] is that refusal's bounded list (A1-10).
 */
data class TargetCheck(val reason: String?, val detail: List<String> = emptyList())

/** The facts a refusal of one target was given under; a change to any of them lifts it (MT-6). */
internal data class MoveScope(val epochN: Long, val epochClaimant: String, val heads: Set<String>, val online: Boolean)

private val MEMBER_ID = Regex("[0-9a-f]{64}")
internal const val EXECUTE_CAPABILITY = "node.execute"
internal const val STORE_CAPABILITY = "store"

/** Whether [member] can take an agent over: an active member that both runs agents and stores their logs (P-30). */
internal fun ConstellationMember.runsAndStores(): Boolean =
    state == MemberState.ACTIVE && capabilities.containsAll(listOf(EXECUTE_CAPABILITY, STORE_CAPABILITY))

/** The members a holder may move an agent to (MT-3): eligible, well-formed, not the holder, by node id. */
internal fun ConstellationRoster.moveEligible(): List<ConstellationMember> =
    members.filter { it.id != self && MEMBER_ID.matches(it.id.hex) && it.runsAndStores() }.sortedBy { it.id.hex }

private fun AgentPlacement.isActiveHolder(node: CoreNodeId): Boolean =
    state == ACTIVE_STATE && holderNodeId == node.hex && epochClaimant == node.hex

private const val ACTIVE_STATE = "active"

/** A move the target or the holder refused before it started, with the refusal's stable code (move-check-v1 NC-4, NC-5). */
class MoveRefusedException(val code: String) : Exception("move refused: $code")
