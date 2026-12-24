package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.presence.ActiveTurnCoordinator
import ca.oculair.baken.data.presence.ActiveTurnIdentity
import ca.oculair.baken.data.presence.ActiveTurnPhase
import ca.oculair.baken.data.presence.ActiveTurnState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Captures the displayed direct turn; a late callback cannot interrupt its replacement. */
fun captureDirectStop(
    coordinator: ActiveTurnCoordinator,
    stillCurrent: () -> Boolean,
    abort: suspend (ActiveTurnState, ActiveTurnIdentity) -> Boolean,
): ChatStop {
    val state = coordinator.state.value
    if (state.phase == ActiveTurnPhase.Idle) return ChatStop.Hidden
    if (state.phase == ActiveTurnPhase.Cancelling) return ChatStop.Stopping
    val identity = state.identity() ?: return ChatStop.Hidden
    val key = "direct:${identity.runId.length}:${identity.runId}:${identity.turnId}"
    return CapturedStopOffer(coordinator, identity) {
        if (stillCurrent()) coordinator.interrupt(identity, key) {
            val accepted = runCatching { abort(state, identity) }.getOrDefault(false)
            currentCoroutineContext().ensureActive()
            if (!accepted) coordinator.refuseDirectStop(state, identity, key)
            accepted
        }
    }
}

/** Callbacks are not part of the displayed handle's identity. */
internal data class CapturedStopOffer<Owner, Handle>(private val owner: Owner, private val handle: Handle) : ChatStop.Offered {
    private var action: () -> Unit = {}

    constructor(owner: Owner, handle: Handle, action: () -> Unit) : this(owner, handle) {
        this.action = action
    }

    override fun press() = action()
}

private fun ActiveTurnState.identity(): ActiveTurnIdentity? {
    val run = runId ?: return null
    val turn = turnId ?: return null
    return ActiveTurnIdentity(run, turn)
}
