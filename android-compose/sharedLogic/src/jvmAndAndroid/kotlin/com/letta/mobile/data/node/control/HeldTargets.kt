package com.letta.mobile.data.node.control

import com.letta.mobile.data.node.membership.ConstellationRoster

/** One holder-side read for node.move.targets: the answer and the roster it came from (for member names). */
internal class HeldTargets(private val targets: MoveTargets, private val roster: ConstellationRoster) {
    /** What must not change between the two reads of one request (MT-7): epoch, holder, heads and the eligible set. */
    fun scope(): List<Any> = listOf(targets.epochN, targets.epochClaimant, targets.heads, targets.online.keys)

    fun toResponse(): MoveTargetsResponse {
        val names = roster.members.associate { it.id to it.name }
        val rows = targets.online.map { (node, online) -> MoveTargetRow(node.hex, names[node], online, check = null) }
        return MoveTargetsResponse(
            ControlEpoch(targets.epochN.toULong(), targets.epochClaimant), targets.heads.sorted(), rows,
        )
    }
}
