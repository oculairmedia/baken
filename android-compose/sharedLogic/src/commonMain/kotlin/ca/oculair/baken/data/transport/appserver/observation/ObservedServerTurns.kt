package ca.oculair.baken.data.transport.appserver.observation

import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface ServerTurnState {
    data object Unknown : ServerTurnState
    data object Idle : ServerTurnState
    data class Running(val id: AppServerTurnId) : ServerTurnState
}

internal class ObservedServerTurns {
    private val lock = SynchronizedObject()
    private val active = MutableStateFlow<Map<AppServerRuntimeScope, ServerTurnState>>(emptyMap())
    val running = active.asStateFlow()
    private val sequences = mutableMapOf<AppServerRuntimeScope, Long>()
    private var generation = 0L

    fun reset(next: Long) = synchronized(lock) {
        generation = next
        sequences.clear()
        active.value = active.value.mapValues { ServerTurnState.Unknown }
    }

    fun observe(received: AppServerReceivedFrame) = synchronized(lock) {
        if ((received.connectionGeneration ?: generation) != generation) return@synchronized
        val frame = received.frame
        val scope = frame.runtime?.copy(actingUserId = null) ?: return@synchronized
        val next = when (frame) {
            is AppServerInboundFrame.UpdateLoopStatus -> frame.eventSeq to status(frame)
            is AppServerInboundFrame.TurnFinished -> {
                val current = active.value[scope] as? ServerTurnState.Running ?: return@synchronized
                if (current.id != frame.turnId) return@synchronized
                frame.eventSeq to ServerTurnState.Idle
            }
            else -> return@synchronized
        }
        if (next.first <= (sequences[scope] ?: Long.MIN_VALUE)) return@synchronized
        sequences[scope] = next.first
        active.value += scope to next.second
    }

    private fun status(frame: AppServerInboundFrame.UpdateLoopStatus): ServerTurnState {
        val status = frame.loopStatus
        val id = status.turnId?.takeIf { it.value.isNotBlank() }
        return when (status.status) {
            "WAITING_ON_INPUT", "IDLE" -> ServerTurnState.Idle
            else -> id?.let(ServerTurnState::Running) ?: ServerTurnState.Unknown
        }
    }
}
