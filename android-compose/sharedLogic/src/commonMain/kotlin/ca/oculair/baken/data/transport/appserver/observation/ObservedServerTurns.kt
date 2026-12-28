package ca.oculair.baken.data.transport.appserver.observation

import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Authoritative turn knowledge for one App Server runtime on the current connection. */
internal sealed interface ServerTurnState {
    /** No current authority to stop or declare the runtime idle. */
    data object Unknown : ServerTurnState
    /** The server reported that no turn is running. */
    data object Idle : ServerTurnState
    /**
     * The server identified the exact running turn.
     * @property id The turn a Stop must name.
     */
    data class Running(val id: AppServerTurnId) : ServerTurnState
}

/** Read-only turn observations, keyed by runtime; an absent runtime is unknown. */
internal interface ServerTurnObservation {
    /** Exact turn knowledge from status and terminal frames. */
    val runningServerTurns: StateFlow<Map<AppServerRuntimeScope, ServerTurnState>>
}

internal class ObservedServerTurns {
    private val lock = SynchronizedObject()
    private val active = MutableStateFlow<Map<AppServerRuntimeScope, ServerTurnState>>(emptyMap())
    val running = active.asStateFlow()
    private val sequences = mutableMapOf<AppServerRuntimeScope, Long>()
    // Survives uncertainty for terminal matching only. Never expose as Stop authority.
    private val unsettled = mutableMapOf<AppServerRuntimeScope, AppServerTurnId>()
    private var generation = 0L

    fun reset(next: Long) = synchronized(lock) {
        generation = next
        sequences.clear()
        active.value = active.value.mapValues { ServerTurnState.Unknown }
    }

    fun hasUnsettledTurn(scope: AppServerRuntimeScope): Boolean = synchronized(lock) { scope in unsettled }

    fun forget(scope: AppServerRuntimeScope): Unit = synchronized(lock) {
        sequences.remove(scope)
        unsettled.remove(scope)
        active.value -= scope
    }

    fun observe(received: AppServerReceivedFrame) = synchronized(lock) {
        if ((received.connectionGeneration ?: generation) != generation) return@synchronized
        val frame = received.frame
        val scope = frame.runtime?.copy(actingUserId = null) ?: return@synchronized
        val next = when (frame) {
            is AppServerInboundFrame.UpdateLoopStatus -> frame.eventSeq to status(frame)
            is AppServerInboundFrame.TurnFinished -> {
                if (frame.turnId == null || unsettled[scope] != frame.turnId) return@synchronized
                frame.eventSeq to ServerTurnState.Idle
            }
            else -> return@synchronized
        }
        if (next.first <= (sequences[scope] ?: Long.MIN_VALUE)) return@synchronized
        sequences[scope] = next.first
        publish(scope, next.second)
    }

    private fun publish(scope: AppServerRuntimeScope, state: ServerTurnState) {
        when (state) {
            is ServerTurnState.Running -> unsettled[scope] = state.id
            ServerTurnState.Idle -> unsettled.remove(scope)
            ServerTurnState.Unknown -> Unit
        }
        active.value += scope to state
    }

    private fun status(frame: AppServerInboundFrame.UpdateLoopStatus): ServerTurnState {
        val status = frame.loopStatus
        val id = status.turnId?.takeIf { it.value.isNotBlank() }
        return when (status.status) {
            "UNKNOWN" -> ServerTurnState.Unknown
            "WAITING_ON_INPUT", "IDLE" -> ServerTurnState.Idle
            else -> id?.let(ServerTurnState::Running) ?: ServerTurnState.Unknown
        }
    }
}
