package com.letta.mobile.data.transport.api

import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.transport.appserver.AppServerLoopStatus
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Exact running turns learned on viewer attach, scoped to one connection without a live feed. */
internal class ReplayedHostTurns(private val report: (List<HostTurnRecord>) -> Unit) {
    private val lock = SynchronizedObject()
    private var generation = 0L
    private var enabled = false
    private val running = mutableMapOf<String, HostTurnRecord>()
    private val superseded = mutableMapOf<String, MutableSet<String>>()

    /** A disconnect loses observation only. The next viewer join can restore the same logical turn. */
    fun reset(next: Long, capabilities: Set<String>?) = synchronized(lock) {
        generation = next
        enabled = capabilities != null && !ConversationFeedWire.supportsLiveFeed(capabilities)
        val detached = running.values.map { it.copy(state = HostTurnState.Unobserved) }
        running.clear()
        superseded.clear()
        if (detached.isNotEmpty()) report(detached)
    }

    fun current(source: Long, conversation: String): HostTurnRecord? = synchronized(lock) {
        running[conversation]?.takeIf { source == generation }
    }

    /** Check before recording a phase as well as before rebinding Stop. A stale phase must not change the idle target. */
    fun accepts(source: Long, scope: AppServerRuntimeScope, status: AppServerLoopStatus): Boolean = synchronized(lock) {
        if (source != generation) return@synchronized false
        val active = running[scope.conversationId] ?: return@synchronized true
        val retired = superseded[scope.conversationId]
        active.accepts(scope, status) && (retired == null || status.activeRunIds.none { it in retired })
    }

    fun open(source: Long, record: HostTurnRecord) = synchronized(lock) {
        if (!enabled || source != generation) return@synchronized
        val key = record.conversationId.value
        val previous = running[key]
        if (previous == record) return@synchronized
        if (previous != null) {
            if (previous.agentId != record.agentId || previous.logicalRunId != record.logicalRunId) return@synchronized
            val retired = superseded.getOrPut(key) { mutableSetOf() }
            if (record.serverRunId.value in retired) return@synchronized
            retired.add(previous.serverRunId.value)
        }
        running[key] = record
        report(listOf(record))
    }

    fun finish(source: Long, record: HostTurnRecord, state: HostTurnState) = synchronized(lock) {
        val key = record.conversationId.value
        if (source != generation || running[key] != record) return@synchronized
        running.remove(key)
        superseded.remove(key)
        report(listOf(record.copy(state = state)))
    }
}

/** A relayed terminal can use the server run as both IDs. A conflicting stamp belongs to another turn. */
internal fun HostTurnRecord.matches(scope: AppServerRuntimeScope, turn: String?, run: String?): Boolean {
    if (!sameScope(scope) || (run != null && run != serverRunId.value)) return false
    return turn == null || turn == logicalRunId.value || (turn == serverRunId.value && run == turn)
}

/** An idle loop may name the prompt it ended. Never apply a different prompt's idle or run promotion. */
private fun HostTurnRecord.accepts(scope: AppServerRuntimeScope, status: AppServerLoopStatus): Boolean {
    if (!sameScope(scope)) return false
    val named = status.clientMessageIdsByRunId
    if (status.activeRunIds.isEmpty()) {
        return named.isEmpty() || named[serverRunId.value]?.singleOrNull() == logicalRunId.value
    }
    val run = status.activeRunIds.singleOrNull() ?: return false
    val sameRun = run == serverRunId.value
    return (sameRun && run !in named) || named[run]?.singleOrNull() == logicalRunId.value
}

private fun HostTurnRecord.sameScope(scope: AppServerRuntimeScope): Boolean =
    agentId.value == scope.agentId && conversationId.value == scope.conversationId
