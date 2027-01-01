package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.runCatchingCancellable

/** A runtime with no previous choice learns the host default only after runtime_start. */
internal class IrohTurnModes(val registry: PermissionModeRegistry?) : (TurnCommand) -> AppServerPermissionMode? {
    override fun invoke(command: TurnCommand): AppServerPermissionMode? =
        registry?.confirmedMode(AppServerRuntimeScope(command.agentId.value, command.conversationId.value))

    suspend fun learn(runtime: AppServerRuntimeScope, client: AppServerClient, requestId: () -> String) {
        val modes = registry ?: return
        val params = PermissionModeRpc.params(runtime.agentId, runtime.conversationId)
        val response = runCatchingCancellable {
            client.adminRpc(AppServerCommand.AdminRpc(requestId(), PermissionModeRpc.GET, params))
        }.getOrNull()
        val reported = response?.takeIf { it.success }?.result?.let(PermissionModeRpc::modeOf)
        if (reported != null) modes.learnInitialMode(runtime, reported)
    }
}
