package com.letta.mobile.data.node.control

import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.core.CoreNodeId

/**
 * The read-only move check (placement-v1 A2) of [agent] against the members [targets] says this holder sees online
 * (MT-9): one call to the core, which asks them at once and answers within about 2 s. A member the core could not
 * confirm is left out, so it reads unconfirmed (MT-5). A core that cannot check (an older core, or this node no longer
 * holds the agent) confirms nobody; the real move still decides.
 */
internal suspend fun CoreNodeHandle.checkOnline(agent: AgentId, targets: MoveTargets): Map<CoreNodeId, TargetCheck> {
    val online = targets.online.filterValues { it }.keys.toList()
    if (online.isEmpty()) return emptyMap()
    val answers = try {
        moveCheck(agent, online)
    } catch (_: CoreException) {
        return emptyMap()
    }
    return answers.filter { it.answered }.associate { CoreNodeId(it.target) to TargetCheck(it.reason, it.detail) }
}

/** These targets with [checks] as each member's move-check answer. */
internal fun MoveTargets.withChecks(checks: Map<CoreNodeId, TargetCheck>): MoveTargets = copy(checks = checks)
