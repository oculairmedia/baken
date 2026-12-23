package ca.oculair.baken.data.transport.appserver.observation

import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Server authority only; timeline ids inside a delta describe rows, not the cancellable lease. */
internal class ObservedServerTurns {
    private val lock = SynchronizedObject()
    private val active = MutableStateFlow<Map<AppServerRuntimeScope, AppServerTurnId>>(emptyMap())
    val running = active.asStateFlow()
    private var generation = 0L
    private var requireStatus = false
    private val synchronizedScopes = mutableSetOf<AppServerRuntimeScope>()
    private val ended = linkedSetOf<Pair<AppServerRuntimeScope, AppServerTurnId>>()
    internal val endedCount get() = synchronized(lock) { ended.size }

    fun reset(next: Long) = synchronized(lock) {
        requireStatus = generation != 0L || active.value.isNotEmpty()
        generation = next
        synchronizedScopes.clear()
        active.value = emptyMap()
    }

    fun observe(received: AppServerReceivedFrame) = synchronized(lock) {
        if ((received.connectionGeneration ?: generation) != generation) return@synchronized
        val frame = received.frame
        val scope = frame.runtime?.copy(actingUserId = null) ?: return@synchronized
        when (frame) {
            is AppServerInboundFrame.StreamDelta -> if (frame.subagentId == null && acceptsDelta(scope)) {
                record(scope, frame.turnId)
            }
            is AppServerInboundFrame.UpdateLoopStatus -> {
                val status = frame.loopStatus
                if (status.turnId != null && scope to status.turnId in ended) return@synchronized
                synchronizedScopes.add(scope)
                record(scope, status.turnId.takeUnless { status.status == "WAITING_ON_INPUT" })
            }
            is AppServerInboundFrame.TurnFinished -> finish(scope, frame.turnId)
            else -> Unit
        }
    }

    private fun acceptsDelta(scope: AppServerRuntimeScope) = !requireStatus || scope in synchronizedScopes

    private fun record(scope: AppServerRuntimeScope, id: AppServerTurnId?) {
        val old = active.value[scope]
        if (id == old || (id != null && scope to id in ended)) return
        if (id != null && old != null) remember(scope, old)
        active.value = if (id == null || id.value.isBlank()) active.value - scope else active.value + (scope to id)
    }

    private fun finish(scope: AppServerRuntimeScope, id: AppServerTurnId?) {
        if (id != null) remember(scope, id)
        if (id == null || active.value[scope] == id) active.value -= scope
    }

    private fun remember(scope: AppServerRuntimeScope, id: AppServerTurnId) {
        ended.add(scope to id)
        if (ended.size > MAX_ENDED) ended.remove(ended.first())
    }

    private companion object {
        const val MAX_ENDED = 256
    }
}
