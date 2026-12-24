package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.abortTurn
import ca.oculair.baken.data.transport.appserver.turn.AppServerStopOutcome
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val TURN_COMMAND = "turn.command"

/** Refuse before the router's conversation-owner lookup can touch the App Server. */
internal fun AdminRpcInvocation.allowsTurnCommand(): Boolean {
    if (method != TURN_COMMAND) return true
    val conversation = params?.stringField("conversation_id") ?: return false
    return context.canAccessConversation(conversation) &&
        IrohPeerCapabilities.isAllowed(context.grantedCapabilities, IrohPeerCapabilities.CHAT_SEND)
}

internal fun AdminRpcRouter.registerTurnCommand(client: AppServerClient?) {
    registerScoped(TURN_COMMAND) { params, _ ->
        if (params?.stringField("op") != "stop") adminError("invalid_op")
        val key = params.stringField("key") ?: adminError("invalid_key")
        val turn = params.stringField("turn") ?: adminError("invalid_turn")
        val runtime = AppServerRuntimeScope(
            agentId = params.stringField("agent_id") ?: adminError("invalid_agent"),
            conversationId = params.stringField("conversation_id") ?: adminError("invalid_conversation"),
        )
        val upstream = client ?: adminError("app_server_unavailable")
        upstream.abortTurn(runtime, AppServerTurnId(turn), RequestId(NativeAdmin.requestId())).stopResult(key)
    }
}

private fun JsonObject.stringField(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun AppServerStopOutcome.stopResult(key: String): JsonObject = buildJsonObject {
    put("key", key)
    when (this@stopResult) {
        AppServerStopOutcome.Stopped -> put("status", "accepted")
        AppServerStopOutcome.Pending -> put("status", "pending")
        AppServerStopOutcome.StaleTurn -> reject("stale_turn")
        AppServerStopOutcome.NotStopped -> reject("not_stopped")
        AppServerStopOutcome.Unsupported -> reject("unsupported")
        is AppServerStopOutcome.Failed -> reject("abort_failed")
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.reject(code: String) {
    put("status", "rejected")
    put("code", code)
}
