package ca.oculair.baken.ui.shell.pages

import ca.oculair.baken.ui.shell.pages.home.RecentPageEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageActions
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageInput
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageMapping
import ca.oculair.baken.ui.shell.shellConversationsPage
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import kotlin.time.Clock

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.chats_show_hidden
import ca.oculair.baken.sharedui.resources.chats_hidden
import ca.oculair.baken.sharedui.resources.chats_hide
import ca.oculair.baken.sharedui.resources.chats_reveal
import ca.oculair.baken.sharedui.resources.chats_origin
import ca.oculair.baken.sharedui.resources.chats_unknown
import ca.oculair.baken.sharedui.resources.chats_more
import ca.oculair.baken.sharedui.resources.chats_search_titles
import ca.oculair.baken.sharedui.resources.chats_failure
import ca.oculair.baken.sharedui.resources.chats_undo
import ca.oculair.baken.sharedui.resources.chats_changed

/** A private browse session. Never seed Home or its reconnect cache with the opt-in page. */
internal class VisibilityBrowser(private val graph: SessionRepositoryGraph) {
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
        val reply = graph.channelTransport.adminRpc("conversation.list", "/v1/conversations", query.toString())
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
        val reply = graph.channelTransport.adminRpc("conversation.update", "/v1/conversations/$id", body.toString())
        check(reply.success && (reply.result as? JsonObject)?.get("hidden") == JsonPrimitive(hidden))
        overrides = overrides + (id to hidden)
        changed = if (undo) null else id to !hidden
    }

    private companion object {
        const val PAGE_SIZE = 40
    }
}

/** The existing roster and open action, with a separate cursor only while inspecting hidden chats. */
@Composable
internal fun ShellFleetConversations(
    graph: SessionRepositoryGraph,
    home: HomePageController,
    navigator: ShellWorkspaceNavigator,
    modifier: Modifier,
) {
    val homeState by home.state.collectAsState()
    val recent = homeState.fleet.recent
    val browser = remember(graph) { VisibilityBrowser(graph) }
    val scope = rememberCoroutineScope()
    var show by remember(graph) { mutableStateOf(false) }
    var search by remember(graph) { mutableStateOf("") }
    LaunchedEffect(show, search, browser) {
        browser.rows = emptyList()
        browser.after = null
        if (show) browser.attempt { browser.more(search) }
    }
    val indexed = browser.rows.associateBy { it.id.value }
    fun hidden(id: String) = browser.overrides[id] ?: (indexed[id]?.hidden == true)
    val summaries = if (show) browser.rows.map {
        ChatConversationSummary(it.id.value, it.summary ?: it.id.value, it.agentName ?: it.agentId.value,
            it.updatedAt.orEmpty(), it.tags.joinToString(), agentId = it.agentId.value)
    } else recent.filterNot { hidden(it.conversationId) }.map {
        ChatConversationSummary(it.conversationId, it.title, it.agentName, it.updatedAtLabel, it.preview, agentId = it.agentId)
    }
    val state = ConversationsPageMapping.state(ConversationsPageInput(conversations = summaries), Clock.System.now())
    val owners = summaries.associate { it.id to it.agentId }
    val actions = ConversationsPageActions(
        conversations = ShellAgentPanelActions(onConversationSelected = { navigator.openFleetConversation(it, owners[it]) }),
        browseOnly = true,
        visibilityAction = { id ->
            if (hidden(id)) {
                Text(stringResource(Res.string.chats_hidden))
                Text(stringResource(Res.string.chats_origin, indexed[id]?.createdAt ?: stringResource(Res.string.chats_unknown)))
            }
            TextButton(enabled = !browser.busy, onClick = { scope.launch { browser.change(id, !hidden(id)) } }) {
                Text(stringResource(if (hidden(id)) Res.string.chats_reveal else Res.string.chats_hide))
            }
        },
        pageEnd = { if (!show) RecentPageEnd(home, recent.size) },
    )
    Column(modifier) {
        FilterChip(selected = show, enabled = !browser.busy, onClick = { show = !show },
            label = { Text(stringResource(Res.string.chats_show_hidden)) })
        if (show) {
            OutlinedTextField(search, { search = it }, singleLine = true,
                label = { Text(stringResource(Res.string.chats_search_titles)) })
            if (browser.after != null) {
                TextButton(enabled = !browser.busy, onClick = { scope.launch { browser.attempt { browser.more(search) } } }) {
                    Text(stringResource(Res.string.chats_more))
                }
            }
        }
        if (browser.failed) Text(stringResource(Res.string.chats_failure))
        browser.changed?.let { (id, previous) ->
            Row {
                Text(stringResource(Res.string.chats_changed))
                TextButton(onClick = { scope.launch { browser.change(id, previous, undo = true) } }) {
                    Text(stringResource(Res.string.chats_undo))
                }
            }
        }
        shellConversationsPage(state, actions).Content(ShellDestination.Chat(), Modifier.weight(1f))
    }
}
