package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.presence.ActiveTurnCoordinator
import ca.oculair.baken.data.presence.ActiveTurnIdentity
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.presence.ActiveTurnState
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Captures the displayed direct turn; a late callback cannot interrupt its replacement. */
@OptIn(ExperimentalUuidApi::class)
fun captureDirectStop(
    coordinator: ActiveTurnCoordinator,
    stillCurrent: () -> Boolean,
    abort: suspend (ActiveTurnState, ActiveTurnIdentity) -> Boolean,
): ChatStop {
    val state = coordinator.state.value
    if (state.phase == ActiveTurnPhase.Idle) return ChatStop.Hidden
    if (state.phase == ActiveTurnPhase.Cancelling) return ChatStop.Stopping
    val identity = state.identity() ?: return ChatStop.Hidden
    return object : ChatStop.Offered {
        override fun press() {
            if (stillCurrent()) coordinator.interrupt(identity, Uuid.random().toString()) { abort(state, identity) }
        }
    }
}

private fun ActiveTurnState.identity(): ActiveTurnIdentity? {
    val run = runId ?: return null
    val turn = turnId ?: return null
    return ActiveTurnIdentity(run, turn)
}
