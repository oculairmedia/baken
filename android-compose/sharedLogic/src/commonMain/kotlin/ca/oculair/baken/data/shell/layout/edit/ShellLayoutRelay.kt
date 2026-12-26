package ca.oculair.baken.data.shell.layout.edit

import ca.oculair.baken.data.controller.extras.identity.ToolCallScope
import ca.oculair.baken.data.controller.extras.ExternalToolCaller
import ca.oculair.baken.data.controller.extras.claimedToolCaller
import ca.oculair.baken.data.controller.extras.ExternalToolResult
import ca.oculair.baken.data.controller.extras.HostExternalTool
import ca.oculair.baken.data.controller.extras.relay.AppToolCallResult
import ca.oculair.baken.data.controller.extras.relay.AppToolCallScope
import ca.oculair.baken.data.controller.extras.relay.AppToolRelayAnswerer
import ca.oculair.baken.data.controller.extras.relay.AppToolRelayHost
import ca.oculair.baken.data.controller.extras.relay.AppToolRelayResponder
import ca.oculair.baken.util.runCatchingCancellable
import kotlin.time.Duration
import kotlinx.serialization.json.JsonObject

/**
 * `shell_layout` for agents an Iroh host serves: the host offers [ShellLayoutRelayTool] under the
 * tool's own name, description and schema, and the call runs in the app viewing the conversation
 * through [answerer], with the same [ShellLayoutTool] (and so the same receipts and Undo notice) as
 * a local call. [TOOLS] is the allow-list both sides relay.
 */
object ShellLayoutRelay {
    /** The tools relayed between an Iroh host and its apps. */
    val TOOLS: Set<String> = setOf(ShellLayoutTool.NAME)

    /** The host's relay, relaying [TOOLS] only. */
    fun host(timeout: Duration = AppToolRelayHost.DEFAULT_TIMEOUT): AppToolRelayHost = AppToolRelayHost(TOOLS, timeout)

    /** The host tools that stand in for the app's, calling [relay]. */
    fun hostTools(relay: AppToolRelayHost): List<HostExternalTool> = listOf(ShellLayoutRelayTool(relay))

    /** Runs relayed calls with a [ShellLayoutTool] on [port]; any tool off [TOOLS] is refused. */
    fun answerer(port: ShellLayoutAgentPort = ShellLayoutAgentPort.Shared): AppToolRelayAnswerer {
        val tool = ShellLayoutTool(port)
        return AppToolRelayAnswerer { request ->
            if (request.toolName !in TOOLS) {
                AppToolCallResult("This app does not run ${request.toolName.ifEmpty { "that tool" }} for its host.", isError = true)
            } else {
                runCatchingCancellable { tool.invoke(request.input, request.scope.toCaller()).toRelayResult() }
                    .getOrElse { failure -> AppToolCallResult("${tool.name} failed in the app: ${failure.message}", isError = true) }
            }
        }
    }

    /** Makes this process's Iroh connections answer relayed `shell_layout` calls on the shared port. */
    fun install(): AutoCloseable = AppToolRelayResponder.install(answerer())
}

/**
 * The Iroh host's `shell_layout`: the app tool's definition (name, description, schema), applying
 * nothing on the host. It answers with whatever the app viewing the caller's conversation returns
 * through [relay].
 */
private class ShellLayoutRelayTool(
    private val relay: AppToolRelayHost,
) : HostExternalTool by ShellLayoutTool(ShellLayoutAgentPort()) {
    override suspend fun invoke(input: JsonObject, agent: String?): ExternalToolResult =
        invoke(input, claimedToolCaller(ToolCallScope(agent)))

    override suspend fun invoke(input: JsonObject, caller: ExternalToolCaller): ExternalToolResult =
        relay.call(name, input, AppToolCallScope(caller.agentId, caller.conversationId, caller.toolCallId)).toToolResult()
}

/** A scope relayed from the host: this app cannot vouch for how the host learned it, so it is claimed. */
private fun AppToolCallScope.toCaller() = claimedToolCaller(ToolCallScope(agentId, conversationId, toolCallId))

private fun ExternalToolResult.toRelayResult(): AppToolCallResult = when (this) {
    is ExternalToolResult.Success -> AppToolCallResult(content)
    is ExternalToolResult.Error -> AppToolCallResult(error, isError = true)
}

private fun AppToolCallResult.toToolResult(): ExternalToolResult =
    if (isError) ExternalToolResult.Error(text) else ExternalToolResult.Success(text)
