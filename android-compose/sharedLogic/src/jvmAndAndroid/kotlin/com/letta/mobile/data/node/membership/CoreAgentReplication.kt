package com.letta.mobile.data.node.membership

import com.letta.mobile.core.ffi.ReplicationStatus as CoreReplicationStatus
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.placement.AgentReplication
import com.letta.mobile.data.node.placement.AgentReplicationSource
import com.letta.mobile.data.node.placement.HolderPresence
import com.letta.mobile.data.node.placement.ReplicationIndicator
import com.letta.mobile.data.node.placement.ReplicationStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn

/**
 * The replication indicator of one agent over a running core [node] (replication-v1 R-9): the core's replication
 * stream of the agent folded with the roster (the holder's name and presence, presence-v1). Three core streams per
 * agent in view, whatever the roster's size, and no timer. A stream that fails shows nothing rather than a guess.
 */
internal fun CoreNodeHandle.agentReplication(agent: AgentId): Flow<AgentReplication?> =
    combine(replication(agent), rosterViews()) { status, roster -> status?.let { indicatorOf(it, roster) } }
        .catch { emit(null) }
        .distinctUntilChanged()

/** R-9 for one status against the [roster] it was read with. */
internal fun indicatorOf(status: CoreReplicationStatus, roster: ConstellationRoster): AgentReplication? {
    val holder = status.holder?.let { hex -> roster.members.firstOrNull { it.id.hex == hex } }
    val indicator = ReplicationIndicator.of(
        ReplicationStatus(status.holder, status.state, status.behind.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()),
        self = roster.self.hex,
        holder = holder?.presence?.toHolderPresence(),
    ) ?: return null
    val name = status.holder?.let { hex -> holder?.name?.takeIf { it.isNotBlank() } ?: hex.take(SHORT_ID) }
    return AgentReplication(indicator, name)
}

/** presence-v1 PR-8 as the fold reads it: unknown is no presence at all, never offline. */
private fun MemberPresence.toHolderPresence(): HolderPresence? = when (this) {
    MemberPresence.Online -> HolderPresence(online = true, lastSeen = null)
    is MemberPresence.LastSeen -> HolderPresence(online = false, lastSeen = at)
    MemberPresence.Unknown -> null
}

/**
 * The indicator source over the core node a host publishes: each [CoreNodeHandle] (null while the host runs none)
 * serves the indicator of the agent asked for; with none there is nothing to show.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun Flow<CoreNodeHandle?>.agentReplicationSource(): AgentReplicationSource = AgentReplicationSource { agent ->
    flatMapLatest { node -> node?.agentReplication(agent) ?: flowOf(null) }.flowOn(Dispatchers.Default)
}

/**
 * The indicator source of a core node built only when something first reads it, off the caller's thread, like
 * [com.letta.mobile.data.node.control.lazyExecutionPickerSource].
 */
fun lazyAgentReplicationSource(node: () -> Flow<CoreNodeHandle?>): AgentReplicationSource = AgentReplicationSource { agent ->
    flow { emitAll(node().agentReplicationSource().of(agent)) }.flowOn(Dispatchers.Default)
}

private const val SHORT_ID = 8
