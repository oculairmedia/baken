package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.runtime.ModeChangeResult
import ca.oculair.baken.data.runtime.PermissionModeRegistry
import ca.oculair.baken.data.runtime.setPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope

/**
 *  (moved from desktop's App Server gateway): the
 * [PermissionModeGateway] of a session that runs the App Server turn engine itself. A change goes
 * through [permissionModes] (shown pending, recorded once the server echoes it) and out as the
 * engine's `change_device_state`; desktop's gateway and the web's chat page both bind it.
 */
class EnginePermissionModes(
    private val engine: AppServerTurnEngine?,
    override val permissionModes: PermissionModeRegistry?,
) : PermissionModeGateway {
    override suspend fun setPermissionMode(runtime: AppServerRuntimeScope, mode: AppServerPermissionMode): Boolean =
        permissionModes?.change(runtime, mode) { requested ->
            engine?.setPermissionMode(runtime, requested) ?: ModeChangeResult.Unconfirmed
        } ?: false
}
