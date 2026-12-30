package ca.oculair.baken.data.transport.appserver.observation

import ca.oculair.baken.data.model.SubagentStatus
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Absence is not uncertainty: only previously observed channels need a fresh snapshot after loss. */
internal class HostActivity {
    private val lock = SynchronizedObject()
    private val turns = ObservedServerTurns()
    private val workers = mutableMapOf<Pair<AppServerRuntimeScope, String>, Pair<Long, Boolean>>()
    private var generation = 0L

    fun reset(next: Long) = synchronized(lock) {
        generation = next
        turns.reset(next)
        workers.keys.toList().forEach { workers[it] = Long.MIN_VALUE to true }
    }

    fun busy(agent: String): Boolean = busyMatching { it.agentId == agent }

    fun busy(scope: AppServerRuntimeScope): Boolean = busyMatching { it == scope }

    private fun busyMatching(matches: (AppServerRuntimeScope) -> Boolean): Boolean = synchronized(lock) {
        turns.running.value.any { (scope, state) -> matches(scope) && state != ServerTurnState.Idle } ||
            workers.any { (key, status) -> matches(key.first) && status.second }
    }

    fun hasRunningTurn(scope: AppServerRuntimeScope): Boolean = synchronized(lock) {
        turns.hasUnsettledTurn(scope)
    }

    fun forget(scope: AppServerRuntimeScope): Unit = synchronized(lock) {
        turns.forget(scope)
        workers.remove(scope to "processes")
        workers.remove(scope to "subagents")
    }

    fun observe(received: AppServerReceivedFrame) = synchronized(lock) {
        if ((received.connectionGeneration ?: generation) != generation) return@synchronized
        turns.observe(received)
        val frame = received.frame
        val scope = frame.runtime?.copy(actingUserId = null) ?: return@synchronized
        val kind = when (frame) {
            is AppServerInboundFrame.UpdateDeviceStatus -> "processes"
            is AppServerInboundFrame.UpdateSubagentState -> "subagents"
            else -> return@synchronized
        }
        val key = scope to kind
        val state = when (frame) {
            is AppServerInboundFrame.UpdateDeviceStatus -> {
                val rows = frame.deviceStatus["background_processes"] ?: frame.deviceStatus["backgroundProcesses"]
                if (rows == null && key !in workers) return@synchronized
                frame.eventSeq to ((rows as? JsonArray)?.isEmpty() != true)
            }
            is AppServerInboundFrame.UpdateSubagentState -> frame.eventSeq to frame.subagents.any {
                SubagentStatus.normalize((it["status"] as? JsonPrimitive)?.content) !in terminal
            }
            else -> return@synchronized
        }
        if (state.first > (workers[key]?.first ?: Long.MIN_VALUE)) workers[key] = state
    }
}

private val terminal = setOf(SubagentStatus.COMPLETED, SubagentStatus.FAILED, SubagentStatus.CANCELLED)
