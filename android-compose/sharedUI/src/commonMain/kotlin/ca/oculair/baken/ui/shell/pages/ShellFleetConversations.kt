package ca.oculair.baken.ui.shell.pages

import androidx.compose.material3.Text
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
import ca.oculair.baken.data.home.FleetRecentConversation
import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.chats_changed
import ca.oculair.baken.sharedui.resources.chats_failure
import ca.oculair.baken.sharedui.resources.chats_hidden
import ca.oculair.baken.sharedui.resources.chats_hide
import ca.oculair.baken.sharedui.resources.chats_origin
import ca.oculair.baken.sharedui.resources.chats_reveal
import ca.oculair.baken.sharedui.resources.chats_search_titles
import ca.oculair.baken.sharedui.resources.chats_unknown
import ca.oculair.baken.sharedui.resources.chats_untitled
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.ui.components.foundation.LettaSearchField
import ca.oculair.baken.ui.components.foundation.LettaSearchOptions
import ca.oculair.baken.ui.host.LocalOverlayHost
import ca.oculair.baken.ui.host.Overlay
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageActions
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageInput
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageMapping
import ca.oculair.baken.ui.shell.pages.home.RecentPageEnd
import ca.oculair.baken.ui.shell.shellConversationsPage
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import ca.oculair.baken.ui.shell.sidebar.ShellArchiveFilter
import ca.oculair.baken.util.time.TimeLabels
import kotlin.time.Clock
import kotlinx.coroutines.delay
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
    val browse = remember(graph) { FleetBrowseState(VisibilityBrowser(graph.channelTransport::adminRpc)) }
    browse.LoadPage()
    val summaries = browse.summaries(recent)
    val state = ConversationsPageMapping.state(browse.input(summaries), Clock.System.now())
    val owners = summaries.associate { it.id to it.agentId }
    val actions = browse.actions(home, recent.size) { navigator.openFleetConversation(it, owners[it]) }
    shellConversationsPage(state, actions).Content(ShellDestination.Chat(), modifier)
}

private class FleetBrowseState(val browser: VisibilityBrowser) {
    var filter by mutableStateOf<ShellArchiveFilter?>(ShellArchiveFilter.Active)
    var search by mutableStateOf("")
    var step by mutableStateOf(0)
    val active get() = filter == ShellArchiveFilter.Active

    fun select(next: ShellArchiveFilter?, query: String = "") {
        if (filter == next && search == query) return
        browser.reset()
        step = 0
        search = query
        filter = next
    }

    fun input(rows: List<ChatConversationSummary>) = ConversationsPageInput(
        conversations = rows,
        archiveFilter = filter ?: ShellArchiveFilter.All,
        loading = browser.loading && rows.isEmpty(),
    )
}

@Composable
private fun FleetBrowseState.LoadPage() {
    LaunchedEffect(browser, filter, search, step) {
        if (!active) {
            if (step == 0 && search.isNotEmpty()) delay(SEARCH_DELAY)
            browser.load(search, filter)
        }
    }
}

@Composable
private fun FleetBrowseState.summaries(recent: List<FleetRecentConversation>): List<ChatConversationSummary> {
    return if (active) recent.filterNot { browser.overrides[it.conversationId] == true }.map {
        ChatConversationSummary(it.conversationId, it.title, it.agentName, it.updatedAtLabel, it.preview, agentId = it.agentId)
    } else browser.browseRows(filter)
}

@Composable
private fun FleetBrowseState.actions(home: HomePageController, count: Int, open: (String) -> Unit): ConversationsPageActions {
    val menu = visibilityMenuAction(browser, filter == null)
    return ConversationsPageActions(
        conversations = ShellAgentPanelActions(
            onConversationSelected = open,
            onArchiveFilterChange = { select(it) },
        ),
        browseOnly = true,
        hiddenLabel = stringResource(Res.string.chats_hidden),
        showingHidden = filter == null,
        onHidden = { select(null) },
        onReload = { if (!active && !browser.loading) step++ },
        rowMenu = { menu(it.id) },
        search = {
            if (!active) LettaSearchField(search, { select(filter, it) },
                options = LettaSearchOptions(placeholder = stringResource(Res.string.chats_search_titles)))
            if (browser.failed) Text(stringResource(Res.string.chats_failure))
        },
        pageEnd = { PageEnd(home, count) },
    )
}

@Composable
private fun FleetBrowseState.PageEnd(home: HomePageController, count: Int) {
    if (active) RecentPageEnd(home, count)
    else if (!browser.loading && !browser.failed && browser.after != null) {
        LaunchedEffect(browser.after) { step++ }
    }
}

@Composable
private fun VisibilityBrowser.browseRows(filter: ShellArchiveFilter?): List<ChatConversationSummary> {
    val untitled = stringResource(Res.string.chats_untitled)
    val unknown = stringResource(Res.string.chats_unknown)
    return rows.filter { (overrides[it.id.value] ?: (it.hidden == true)) == (filter == null) }.map {
        val created = it.createdAt?.let { date -> TimeLabels.ageLabel(date) } ?: unknown
        val preview = if (filter == null) stringResource(Res.string.chats_origin, created) else it.tags.joinToString()
        ChatConversationSummary(it.id.value, it.summary?.takeIf(String::isNotBlank) ?: untitled, it.agentName ?: it.agentId.value,
            it.updatedAt.orEmpty(), preview, agentId = it.agentId.value, archived = filter == ShellArchiveFilter.Archived)
    }
}

@Composable
private fun visibilityMenuAction(browser: VisibilityBrowser, hidden: Boolean): (String) -> List<LettaMenuItem> {
    val scope = rememberCoroutineScope()
    val overlays = LocalOverlayHost.current
    val label = stringResource(if (hidden) Res.string.chats_reveal else Res.string.chats_hide)
    val changed = stringResource(Res.string.chats_changed)
    return { id ->
        visibilityMenu(label, !browser.busy) {
            scope.launch {
                browser.change(id, !hidden)
                if (!browser.failed) {
                    overlays?.show(Overlay.undo(changed, key = "chat-visibility-$id", onUndo = {
                        scope.launch { browser.change(id, hidden, undo = true) }
                    }, onCommit = {}))
                }
            }
        }
    }
}

internal fun visibilityMenu(label: String, enabled: Boolean, toggle: () -> Unit): List<LettaMenuItem> =
    listOf(LettaMenuItem(label, enabled = enabled, onClick = toggle))

private const val SEARCH_DELAY = 300L
