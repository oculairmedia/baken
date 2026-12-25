package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface StopAnswer {
    data object Accepted : StopAnswer
    data object Pending : StopAnswer
    data object Stale : StopAnswer
    data class Refused(val code: String) : StopAnswer
}

internal interface StopEndpoint {
    suspend fun stop(agent: AgentId, conversation: ConversationId, turn: AppServerTurnId, key: RequestId): StopAnswer
    suspend fun resync(agent: AgentId, conversation: ConversationId)
}

internal class ChannelStopEndpoint(
    private val adminRpc: suspend (String, JsonObject) -> AdminRpcResponse,
    private val refresh: suspend (AgentId, ConversationId) -> Unit,
) : StopEndpoint {
    constructor(transport: IChannelTransport, refresh: suspend (AgentId, ConversationId) -> Unit) :
        this({ method, params -> transport.adminRpc(method, "", params.toString()) }, refresh)

    override suspend fun resync(agent: AgentId, conversation: ConversationId) = refresh(agent, conversation)

    override suspend fun stop(
        agent: AgentId,
        conversation: ConversationId,
        turn: AppServerTurnId,
        key: RequestId,
    ): StopAnswer {
        val params = buildJsonObject {
            put("agent_id", agent.value)
            put("conversation_id", conversation.value)
            put("key", key.value)
            put("op", "stop")
            put("turn", turn.value)
        }
        val reply = runCatching { adminRpc("turn.command", params) }.getOrElse {
            currentCoroutineContext().ensureActive()
            return StopAnswer.Pending
        }
        if (!reply.success) return StopAnswer.Refused(reply.error ?: "refused")
        val result = reply.result as? JsonObject ?: return StopAnswer.Pending
        return decode(result, key)
    }

    private fun decode(result: JsonObject, key: RequestId): StopAnswer {
        if (result.text("key") != key.value) return StopAnswer.Pending
        return when (result.text("status")) {
            "accepted" -> StopAnswer.Accepted
            "rejected" -> rejection(result.text("code"))
            else -> StopAnswer.Pending
        }
    }

    private fun rejection(code: String?): StopAnswer = when (code) {
        null -> StopAnswer.Pending
        "stale_turn" -> StopAnswer.Stale
        else -> StopAnswer.Refused(code)
    }

    private fun JsonObject.text(field: String): String? =
        (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}
