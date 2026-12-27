package ca.oculair.baken.data.plugin.host

import ca.oculair.baken.data.canvas.HostCanvasCaller
import ca.oculair.baken.data.controller.extras.ExternalToolCaller
import ca.oculair.baken.data.controller.extras.ExternalToolResult
import ca.oculair.baken.data.model.PluginId
import ca.oculair.baken.data.plugin.PluginActionInvoker
import ca.oculair.baken.data.plugin.PluginToolDefinition
import ca.oculair.baken.data.plugin.wire.LcpCallException
import ca.oculair.baken.data.plugin.wire.LcpHostHandlers
import ca.oculair.baken.data.plugin.wire.LcpWire
import ca.oculair.baken.plugin.api.ActionCall
import ca.oculair.baken.plugin.api.ActionContext
import ca.oculair.baken.plugin.api.ActionOrigin
import ca.oculair.baken.plugin.api.ActionResult
import ca.oculair.baken.plugin.api.EmitReceipt
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One running plugin: its driver, the handlers its calls reach, and the board those place on. */
class LivePlugin(val driver: PluginDriver, val handlers: LcpHostHandlers, val board: CallerBoard)

/**
 * Agent tool calls to plugin actions (plan section 6.3): the call goes to the plugin's driver with
 * an agent origin, an `emit` in the answer is applied through the plugin's own handlers (rate
 * limits, placement, ownership), and failures come back as tool errors, never exceptions.
 */
internal class PluginToolInvoker(private val live: (PluginId) -> LivePlugin?) : PluginActionInvoker {
    override suspend fun invoke(
        definition: PluginToolDefinition,
        input: kotlinx.serialization.json.JsonObject,
        caller: ExternalToolCaller
    ): ExternalToolResult {
        val plugin = live(PluginId(definition.pluginId)) ?:
            return ExternalToolResult.Error("${definition.pluginId} is not running; enable it on the host")
        val agentId = caller.agentId ?: UNKNOWN_AGENT
        val callId = plugin.board.begin(HostCanvasCaller(agentId, caller.conversationId, caller.toolCallId, caller.identity))
        val origin = ActionOrigin.Agent(agentId, caller.conversationId, caller.toolCallId)
        val call = ActionCall(definition.action, input, ActionContext(origin, callId = callId.value))
        return try {
            answer(plugin, plugin.driver.invoke(call), callId)
        } catch (e: LcpCallException) {
            ExternalToolResult.Error("${definition.name} failed: ${e.message}")
        } finally {
            plugin.board.end(callId)
        }
    }

    /** The answer for the agent; an `emit` in it is applied for this very call, whatever call it names. */
    private suspend fun answer(plugin: LivePlugin, result: ActionResult, callId: PluginCallId): ExternalToolResult = when (result) {
        is ActionResult.Error -> ExternalToolResult.Error("${result.code}: ${result.message}")
        is ActionResult.Ok -> ExternalToolResult.Success(
            content(result, result.emit?.let { plugin.handlers.emit(it.copy(callId = callId.value)) })
        )
    }

    private fun content(result: ActionResult.Ok, receipt: EmitReceipt?): String {
        if (result.structured == null && receipt == null) return result.text
        return buildJsonObject {
            put("text", result.text)
            result.structured?.let { put("structured", it) }
            receipt?.let { put("emit", LcpWire.json.encodeToJsonElement(EmitReceipt.serializer(), it)) }
        }.toString()
    }

    private companion object {
        /** The agent id of a call the App Server sent without a runtime scope. */
        const val UNKNOWN_AGENT = "unknown-agent"
    }
}
