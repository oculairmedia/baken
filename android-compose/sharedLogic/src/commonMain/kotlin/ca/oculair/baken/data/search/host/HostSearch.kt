package ca.oculair.baken.data.search.host

import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcChatGateway
import ca.oculair.baken.data.search.ConversationMessageIndex
import ca.oculair.baken.data.search.ConversationMessageReader
import ca.oculair.baken.data.search.IndexedConversation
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
fun IChannelTransport.hostSearch(fleet: List<Conversation>): MessageSearchSource {
    val gateway by lazy { IrohAdminRpcChatGateway(this) }
    val reader = ConversationMessageReader { id, limit ->
        gateway.listConversationMessages(ConversationId(id), limit, after = null, order = "desc")
    }
    return hostSearch(ConversationMessageIndex(reader, conversations = {
        fleet.map { IndexedConversation(it.id.value, it.agentId.value, it.lastMessageAt ?: it.updatedAt.orEmpty()) }
            .sortedByDescending { it.revision }
    }))
}

fun IChannelTransport?.hostSearch(recent: MessageSearchSource): MessageSearchSource =
    selectSearch(this?.takeIf { METHOD in it.hostCapabilities }?.let(::HostSearch), recent)

internal fun selectSearch(host: MessageSearchSource?, recent: MessageSearchSource): MessageSearchSource =
    host?.withFallback(recent) ?: recent

private class HostSearch(val transport: IChannelTransport) : MessageSearchSource {
    override val capabilities = MessageSearchCapabilities.LOCAL.copy(roles = MessageSearchRole.DEFAULT)

    override suspend fun search(query: MessageSearchQuery): RecentResult {
        val hits = mutableListOf<MessageSearchHit>()
        repeat(5) {
            val page = page(query, hits.size)
            hits += page.hits
            if (page.building || page.hits.size < 20) return RecentResult(hits, building = page.building)
        }
        return RecentResult(hits)
    }

    private suspend fun page(query: MessageSearchQuery, offset: Int): RecentResult {
        val params = buildJsonObject {
            put("query", query.text)
            put("limit", 20)
            put("offset", offset)
            query.agentId?.let { put("agent_id", it) }
            put("roles", query.selection.effectiveRoles().joinToString(",") { it.id })
        }
        val answer = transport.adminRpc(METHOD, "", params.toString())
        check(answer.success)
        val result = requireNotNull(answer.result).jsonObject
        return RecentResult(
            result.getValue("hits").jsonArray.map { it.jsonObject.hit() },
            building = result.getValue("building").jsonPrimitive.content == "true",
        )
    }
}

private fun JsonObject.hit(): MessageSearchHit {
    fun field(key: String) = getValue(key).jsonPrimitive.content
    return MessageSearchHit(
        field("conversation_id"), field("agent_id"), field("message_id"), field("snippet"), field("date"),
        if (field("role") == "user") MessageSearchRole.User else MessageSearchRole.Assistant,
    )
}

/** Preserve the earlier local reader when the host is rebuilding or unreachable. */
fun MessageSearchSource.withFallback(recent: MessageSearchSource): MessageSearchSource = object : MessageSearchSource {
    override val capabilities = this@withFallback.capabilities

    override suspend fun search(query: MessageSearchQuery): RecentResult = try {
        this@withFallback.search(query)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        recent.search(query)
    }
}
