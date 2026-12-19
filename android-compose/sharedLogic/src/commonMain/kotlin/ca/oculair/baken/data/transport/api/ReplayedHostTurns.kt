package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.transport.appserver.AppServerLoopStatus
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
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

    /** A stale phase must not change the idle target or rebind Stop. */
    fun accepts(source: Long, scope: AppServerRuntimeScope, status: AppServerLoopStatus): Boolean {
        return synchronized(lock) {
            if (source != generation) return@synchronized false
            val active = running[scope.conversationId] ?: return@synchronized true
            if (!active.sameScope(scope) || !active.acceptsPrompt(status)) return@synchronized false
            val retired = superseded[scope.conversationId].orEmpty()
            status.activeRunIds.none { it in retired }
        }
    }

    /** An unnamed idle is valid. A promotion to a different run must name exactly this prompt. */
    private fun HostTurnRecord.acceptsPrompt(status: AppServerLoopStatus): Boolean {
        val named = status.clientMessageIdsByRunId
        if (status.activeRunIds.isEmpty()) {
            return named.isEmpty() || named[serverRunId.value]?.singleOrNull() == logicalRunId.value
        }
        val run = status.activeRunIds.singleOrNull() ?: return false
        if (run !in named) return run == serverRunId.value
        return named[run]?.singleOrNull() == logicalRunId.value
    }

    fun open(source: Long, record: HostTurnRecord) {
        synchronized(lock) {
            if (!enabled || source != generation) return@synchronized
            val key = record.conversationId.value
            val previous = running[key]
            if (previous == record) return@synchronized
            if (previous != null && !retireForReplacement(previous, record)) return@synchronized
            running[key] = record
            report(listOf(record))
        }
    }

    /** Only a new server run of this same prompt can replace the Stop target. Called under [lock]. */
    private fun retireForReplacement(previous: HostTurnRecord, next: HostTurnRecord): Boolean {
        if (previous.agentId != next.agentId || previous.logicalRunId != next.logicalRunId) return false
        val retired = superseded.getOrPut(next.conversationId.value) { mutableSetOf() }
        if (next.serverRunId.value in retired) return false
        retired.add(previous.serverRunId.value)
        return true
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
    if (!sameScope(scope)) return false
    if (run != null && run != serverRunId.value) return false
    return when (turn) {
        null, logicalRunId.value -> true
        serverRunId.value -> run == turn
        else -> false
    }
}

private fun HostTurnRecord.sameScope(scope: AppServerRuntimeScope): Boolean =
    agentId.value == scope.agentId && conversationId.value == scope.conversationId
