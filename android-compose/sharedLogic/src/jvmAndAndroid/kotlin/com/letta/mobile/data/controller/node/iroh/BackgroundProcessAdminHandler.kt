package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Forward a background-process stop to the runtime that owns the process; acceptance is not a status
 * update. A row the client resolved to its dispatched subagent's agent id (`subagent_agent_id`)
 * stops through the App Server's `subagent_stop` — the App Server owns no monitor by that row's
 * process id, so the monitor command could only answer "Monitor not found". Every other row stops
 * through `monitor_stop` as before. `stopped` false with acceptance on the subagent arm means
 * nothing was left to stop, which is accepted like the monitor arm's not-found tolerance.
 */
internal fun registerMonitorStop(router: AdminRpcRouter, nativeClient: AppServerClient?) {
    router.registerScoped("monitor.stop") { params, context ->
        val agentId = params.requireParam(AdminParamKey("agent_id"))
        val conversationId = params.requireParam(AdminParamKey("conversation_id"))
        val processId = params.requireParam(AdminParamKey("process_id"))
        if (!context.canAccessConversation(conversationId)) adminError("authz.denied: conversation is out of scope")
        val client = nativeClient ?: adminError("capability_unavailable: monitor operations require the native App Server client")
        param(params, AdminParamKey("subagent_agent_id"))?.let {
            return@registerScoped stopSubagent(client, AppServerRuntimeScope(agentId, conversationId), it)
        }
        val response = client.monitorStop(
            AppServerCommand.MonitorStop(
                requestId = NativeAdmin.requestId(),
                processId = processId,
                runtime = AppServerRuntimeScope(agentId, conversationId),
            ),
        )
        if (!response.success) adminError(response.error ?: "monitor_stop failed")
        buildJsonObject { put("accepted", true) }
    }
}

/** The `subagent_agent_id` arm: forward `subagent_stop` for the parent [runtime] and the named child agent. */
private suspend fun stopSubagent(client: AppServerClient, runtime: AppServerRuntimeScope, subagentAgentId: String): JsonObject {
    if (subagentAgentId.isBlank()) adminError("subagent_agent_id required")
    val response = client.subagentStop(
        AppServerCommand.SubagentStop(requestId = NativeAdmin.requestId(), runtime = runtime, agentId = AgentId(subagentAgentId)),
    )
    if (!response.success) adminError(response.error ?: "subagent_stop failed")
    return buildJsonObject {
        put("accepted", true)
        put("stopped", response.stopped)
    }
}
