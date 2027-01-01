package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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

    /**
     * While the mode of [command]'s conversation is unknown: asks the host once, then waits for whichever report comes first
     * and calls [known]. Null when the mode is known already. The caller cancels the job with its turn.
     */
    fun CoroutineScope.learnFor(
        command: TurnCommand,
        runtime: AppServerRuntimeScope,
        client: AppServerClient,
        requestId: () -> String,
        known: suspend () -> Unit,
    ): Job? = if (invoke(command) != null) null else launch {
        val fetch = launch { learn(runtime, client, requestId) }
        registry?.awaitConfirmation(runtime)
        fetch.cancel()
        if (invoke(command) != null) known()
    }
}
