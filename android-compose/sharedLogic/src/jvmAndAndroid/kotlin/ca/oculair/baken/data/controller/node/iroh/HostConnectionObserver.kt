package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.AppServerControllerState
import ca.oculair.baken.data.controller.node.iroh.lifecycle.ConnectionGeneration
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serialize connection transitions with lifecycle frames and ignore duplicate failures. */
internal suspend fun AppServerController.followHostConnection(
    lock: Mutex,
    connection: ConnectionGeneration,
    onConnected: suspend () -> Unit,
    onFailed: suspend () -> Unit,
) {
    state.collect { status ->
        lock.withLock {
            if (status == AppServerControllerState.Connected) {
                connection.disconnected = false
                onConnected()
            } else if (connection.failed((status as? AppServerControllerState.Disconnected)?.failedGeneration)) {
                onFailed()
            }
        }
    }
}
