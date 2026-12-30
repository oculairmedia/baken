package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycleTurn

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerLoopStatus
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

internal fun HolderLifecycleTurn.running(): JsonObject {
    val status = AppServerLoopStatus("PROCESSING_API_RESPONSE", listOf(id), mapOf(id to listOf(client)), turnId = AppServerTurnId(id))
    return JsonObject(mapOf("loop_status" to Json.encodeToJsonElement(AppServerLoopStatus.serializer(), status)))
}

internal fun HolderLifecycleTurn.ended(key: AppServerRuntimeScope, observed: Boolean): JsonObject {
    val frame = AppServerInboundFrame.TurnFinished(
        key, 0, Instant.now().toString(), "holder:$id", AppServerTurnId(id),
        if (observed) "end_turn" else "error", runId = id,
        error = if (observed) null else "The holder stopped before reporting a result", clientMessageIds = listOf(client),
    )
    return Json.encodeToJsonElement(AppServerInboundFrame.TurnFinished.serializer(), frame).jsonObject
        .let { JsonObject(it.filterKeys { key -> key in HOLDER_TERMINAL_FIELDS }) }
}

private val HOLDER_TERMINAL_FIELDS = setOf("turn_id", "run_id", "stop_reason", "error", "client_message_ids")

private fun AppServerCommand.Input.holderClientId() =
    (payload as? AppServerInputPayload.CreateMessage)?.messages?.singleOrNull()?.clientMessageId?.takeIf { it.isNotBlank() }

internal fun AppServerCommand.Input.holderRequestId(): RequestId? {
    val client = holderClientId() ?: return null
    val identity = listOf(runtime.agentId, runtime.conversationId, client).joinToString("") { "${it.length}:$it" }
    return RequestId(UUID.nameUUIDFromBytes(identity.encodeToByteArray()).toString())
}

internal fun AppServerCommand.Input.holderLifecycleTurn(): HolderLifecycleTurn? =
    holderRequestId()?.let { HolderLifecycleTurn(it.value, checkNotNull(holderClientId())) }

/**
 * Whether the fields of a placement refusal say that another device runs the agent. While it is moving or the core cannot answer,
 * its last turns here still have to end, so those refusals do not count.
 */
internal fun JsonObject.namesAnotherHolder(): Boolean {
    val placement = this["placement"] as? JsonObject ?: return false
    if (placement["holder_node_id"] !is JsonPrimitive || placement["holder_node_id"] is JsonNull) return false
    return (placement["state"] as? JsonPrimitive)?.contentOrNull == "active"
}
