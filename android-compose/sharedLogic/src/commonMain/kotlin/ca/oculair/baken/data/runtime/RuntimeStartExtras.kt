package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.extras.ToolAudience
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeStartClientInfo
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.runCatchingCancellable

internal fun AppServerInboundFrame.RuntimeStartResponse.recordRuntimeStartTelemetry() {
    Telemetry.event(
        "IrohTurn", "runtimeStart.response",
        "success" attr success,
        "hasRuntime" attr (runtime != null),
        "error" attr error,
    )
}

/** Values `runtime_start` takes besides the turn's agent and conversation. */
internal data class RuntimeStartExtras(
    val requestId: String,
    val cwd: String?,
    val mode: AppServerPermissionMode?,
    val clientInfo: AppServerRuntimeStartClientInfo,
)

/**
 * (a): advertise the same external tools the controller would; an omitted field
 * means the server can never emit `external_tool_call_request`.
 * [RuntimeStartExtras.cwd] is the agent's saved default directory.
 */
internal fun TurnCommand.runtimeStart(
    extras: RuntimeStartExtras,
    tools: ExternalToolRegistry?,
): AppServerCommand.RuntimeStart = AppServerCommand.RuntimeStart(
    requestId = extras.requestId,
    agentId = agentId.value,
    conversationId = conversationId.value,
    cwd = extras.cwd,
    mode = extras.mode,
    clientInfo = extras.clientInfo,
    recoverApprovals = true,
    forceDeviceStatus = true,
    externalTools = tools?.advertisedToolsCommandGroups(audience = ToolAudience(agentId.value)),
)

/**
 * The `runtime_start.cwd` for [command] — its agent's saved default, only
 * while the runtime keeps no working directory for the conversation. letta-code switches a
 * conversation to any cwd `runtime_start` carries, and persists every chosen one in its cwd map
 * (`get_cwd_map`; a conversation left in the boot directory has no entry). So a conversation whose
 * folder was picked keeps it when its runtime starts again (a restart, a reconnect), and when the
 * map cannot be read no cwd is sent: the runtime keeps whatever it has.
 */
internal suspend fun AgentDefaultsRepository.newConversationCwd(
    command: TurnCommand,
    client: AppServerClient,
    requestIdFactory: () -> String,
): String? {
    val cwd = cwd(command.agentId) ?: return null
    val map = runCatchingCancellable { client.getCwdMap(AppServerCommand.GetCwdMap(requestIdFactory())) }
        .getOrNull()
        ?.takeIf { it.success }
        ?: return null
    val scope = WorkingDirectoryScopeKey.of(command.agentId.value, command.conversationId.value)
    return cwd.takeUnless { scope in map.cwdMap }
}
