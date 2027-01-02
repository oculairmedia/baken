package ca.oculair.baken.ui.shell.pages

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put

/** A private browse session. Never seed Home or its reconnect cache with the opt-in page. */
internal class VisibilityBrowser(
    private val rpc: suspend (String, String, String?) -> AppServerInboundFrame.AdminRpcResponse,
) {
    var rows by mutableStateOf(emptyList<Conversation>())
    var after by mutableStateOf<String?>(null)
    var failed by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var changed by mutableStateOf<Pair<String, Boolean>?>(null)
    var overrides by mutableStateOf(emptyMap<String, Boolean>())

    suspend fun attempt(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }

    suspend fun more(search: String) {
        val query = buildJsonObject {
            put("include_hidden", true)
            after?.let { put("after", it) }
            if (search.isNotBlank()) put("summary_search", search)
        }
        val reply = rpc("conversation.list", "/v1/conversations", query.toString())
        check(reply.success)
        val page = checkNotNull(reply.result).jsonArray
        val chats = page.mapNotNull { row ->
            if ((row as JsonObject)["agent_id"] !is JsonPrimitive || row["agent_id"].toString() == "null") null
            else LettaJson.adminRpc.decodeFromJsonElement<Conversation>(row)
        }
        rows = (rows + chats).distinctBy { it.id }
        val cursor = (page.lastOrNull() as? JsonObject)?.get("id") as? JsonPrimitive
        after = cursor?.content?.takeIf { page.size == PAGE_SIZE && it != after }
    }

    suspend fun change(id: String, hidden: Boolean, undo: Boolean = false) = attempt {
        val body = buildJsonObject { put("hidden", hidden) }
        val reply = rpc("conversation.update", "/v1/conversations/$id", body.toString())
        check(reply.success && (reply.result as? JsonObject)?.get("hidden") == JsonPrimitive(hidden))
        overrides = overrides + (id to hidden)
        changed = if (undo) null else id to !hidden
    }

    private companion object {
        const val PAGE_SIZE = 40
    }
}
