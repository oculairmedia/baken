package ca.oculair.baken.ui.shell.pages

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.contentOrNull
import ca.oculair.baken.ui.shell.sidebar.ShellArchiveFilter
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

    var loading by mutableStateOf(false)
    private var generation = 0

    /** Invalidate before debouncing; an old transport call can still complete after cancellation. */
    fun reset() {
        generation++
        after = null
        rows = emptyList()
        loading = false
        failed = false
    }

    suspend fun load(search: String, filter: ShellArchiveFilter?) {
        val token = generation
        val target = rows.size + SCREEN
        loading = true
        try {
            repeat(MAX_PAGES) {
                more(search, filter)
                if (finishedStep(token, target)) return
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (token == generation) failed = true
        } finally {
            if (token == generation) loading = false
        }
    }

    private fun finishedStep(token: Int, target: Int): Boolean =
        token != generation || after == null || rows.size >= target

    suspend fun more(search: String, filter: ShellArchiveFilter? = null) {
        val token = generation
        val query = buildJsonObject {
            put("include_hidden", true)
            after?.let { put("after", it) }
            if (search.isNotBlank()) put("summary_search", search)
        }
        val reply = rpc("conversation.list", "/v1/conversations", query.toString())
        currentCoroutineContext().ensureActive()
        if (token != generation) return
        check(reply.success)
        val page = checkNotNull(reply.result).jsonArray
        val chats = page.mapNotNull { row ->
            if (((row as JsonObject)["agent_id"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) null
            else LettaJson.adminRpc.decodeFromJsonElement<Conversation>(row)
        }
        rows = (rows + chats.filter {
            if (filter == null) it.hidden == true else it.hidden != true && filter.admits(it.archived == true)
        }).distinctBy { it.id }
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
        const val SCREEN = 20
        const val MAX_PAGES = 4
        const val PAGE_SIZE = 40
    }
}
