package ca.oculair.baken.data.repository.iroh

import ca.oculair.baken.data.search.MessageSearchCapabilities
import ca.oculair.baken.data.search.MessageSearchHit
import ca.oculair.baken.data.search.MessageSearchQuery
import ca.oculair.baken.data.search.MessageSearchRole
import ca.oculair.baken.data.search.MessageSearchSource
import ca.oculair.baken.data.search.RecentResult

import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val METHOD = "chat.search"

/** Only hosts with a scoped server index advertise this route. */
fun IChannelTransport.hostSearch(): MessageSearchSource? =
    if (METHOD in hostCapabilities) HostSearch(this) else null

private class HostSearch(val transport: IChannelTransport) : MessageSearchSource {
    override val capabilities = MessageSearchCapabilities.LOCAL.copy(roles = MessageSearchRole.DEFAULT)

    override suspend fun search(query: MessageSearchQuery): RecentResult {
        val params = buildJsonObject {
            put("query", query.text)
            query.agentId?.let { put("agent_id", it) }
            put("roles", query.selection.effectiveRoles().joinToString(",") { it.id })
        }
        val answer = transport.adminRpc(METHOD, "", params.toString())
        check(answer.success)
        val result = requireNotNull(answer.result).jsonObject
        return RecentResult(result.getValue("hits").jsonArray.map { it.jsonObject.hit() }).also {
            it.indexing = result.getValue("building").jsonPrimitive.content == "true"
        }
    }
}

private fun JsonObject.hit(): MessageSearchHit {
    fun field(key: String) = getValue(key).jsonPrimitive.content
    return MessageSearchHit(
        field("conversation_id"), field("agent_id"), field("message_id"), field("snippet"), field("date"),
        if (field("role") == "user") MessageSearchRole.User else MessageSearchRole.Assistant,
    )
}
