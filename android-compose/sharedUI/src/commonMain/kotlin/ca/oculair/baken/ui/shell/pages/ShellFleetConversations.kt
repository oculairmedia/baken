package ca.oculair.baken.ui.shell.pages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.chats_changed
import ca.oculair.baken.sharedui.resources.chats_failure
import ca.oculair.baken.sharedui.resources.chats_hidden
import ca.oculair.baken.sharedui.resources.chats_hide
import ca.oculair.baken.sharedui.resources.chats_more
import ca.oculair.baken.sharedui.resources.chats_origin
import ca.oculair.baken.sharedui.resources.chats_reveal
import ca.oculair.baken.sharedui.resources.chats_search_titles
import ca.oculair.baken.sharedui.resources.chats_show_hidden
import ca.oculair.baken.sharedui.resources.chats_undo
import ca.oculair.baken.sharedui.resources.chats_unknown
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageActions
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageInput
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageMapping
import ca.oculair.baken.ui.shell.pages.home.RecentPageEnd
import ca.oculair.baken.ui.shell.shellConversationsPage
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import kotlin.time.Clock
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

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
    val browser = remember(graph) { VisibilityBrowser(graph.channelTransport::adminRpc) }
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
