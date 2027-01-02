package ca.oculair.baken.ui.shell.pages.conversations

import ca.oculair.baken.ui.components.LocalObjectVerbs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import ca.oculair.baken.ui.scroll.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.ui.components.LettaEmptyHint
import ca.oculair.baken.ui.components.choice.LettaSegment
import ca.oculair.baken.ui.components.choice.LettaSegmentedChoice
import ca.oculair.baken.ui.components.choice.LettaSegmentedControl
import ca.oculair.baken.ui.components.LettaInlineError
import ca.oculair.baken.ui.components.LettaRefreshAction
import ca.oculair.baken.ui.components.LettaRefreshable
import ca.oculair.baken.ui.components.list.RosterActions
import ca.oculair.baken.ui.components.list.RosterList
import ca.oculair.baken.ui.components.list.RosterListTag
import ca.oculair.baken.ui.components.list.RosterOptions
import ca.oculair.baken.ui.components.list.RosterRename
import ca.oculair.baken.ui.components.list.RosterSection
import ca.oculair.baken.ui.components.list.RosterSections
import ca.oculair.baken.ui.components.list.RosterSelection
import ca.oculair.baken.ui.components.list.RosterSpec
import ca.oculair.baken.ui.shell.sidebar.CHAT_NAME_PLACEHOLDER
import ca.oculair.baken.ui.shell.sidebar.ShellArchiveFilter
import ca.oculair.baken.ui.shell.sidebar.ShellConversationDialogs
import ca.oculair.baken.ui.shell.sidebar.ShellConversationListUi
import ca.oculair.baken.ui.shell.sidebar.ShellConversationRow
import ca.oculair.baken.ui.shell.sidebar.ShellConversationRowModel
import ca.oculair.baken.ui.shell.sidebar.ShellConversationTags
import ca.oculair.baken.ui.shell.sidebar.conversationRowActions
import ca.oculair.baken.ui.shell.sidebar.shellConversationMenu
import ca.oculair.baken.ui.theme.LettaDimens

/** Test tags of the conversations page. */
internal object ConversationsPageTags {
    const val PAGE = "conversations-page"
    const val LIST = "conversations-page-list"
    /** The Active / Archived / All filter; each segment is tagged [filter]. */
    const val FILTER = "conversations-page-filter"
    internal const val FILTER_SEGMENT_PREFIX = "conversations-page-filter-"
    const val ERROR = "conversations-page-error"
    const val CREATE_AGENT = "conversations-page-create-agent"
    const val REFRESH = "conversations-page-refresh"

    fun filter(filter: ShellArchiveFilter) = FILTER_SEGMENT_PREFIX + filter.name
}

/**
 *  (hard cut S16): every agent's conversations in one roster, the page a chat
 * route without an agent opens. Composed from the shell's primitives only: the agent panel's
 * conversation rows ([ShellConversationRow], with its menu, rename, pin, fork and delete confirm) under
 * one Active / Archived / All filter, all in one [RosterList] grouped by agent.
 * The body reloads through [LettaRefreshable]: a pull on touch, the filter
 * row's refresh on a pointer host. [modifier] carries the host frame's insets.
 */
@Composable
internal fun ConversationsPage(state: ConversationsPageState, actions: ConversationsPageActions, modifier: Modifier = Modifier) {
    Column(modifier.testTag(ConversationsPageTags.PAGE).padding(horizontal = LettaDimens.Space.md)) {
        val error = state.error
        when {
            error != null -> ConversationsPageRefreshable(actions) {
                LettaInlineError(
                    error,
                    Modifier.padding(LettaDimens.Space.lg).testTag(ConversationsPageTags.ERROR),
                    title = null,
                    onRetry = actions.onReload,
                )
            }
            state.noAgents && !state.loading -> ConversationsPageRefreshable(actions) {
                FirstAgentOffer(actions.onCreateAgent, button = Modifier.testTag(ConversationsPageTags.CREATE_AGENT))
            }
            else -> ConversationsRoster(state, actions)
        }
    }
}

/** An error or empty body: a scrolling column, so a pull reaches the refresh. */
@Composable
private fun ColumnScope.ConversationsPageRefreshable(actions: ConversationsPageActions, content: @Composable () -> Unit) {
    LettaRefreshable(refreshing = false, onRefresh = actions.onReload, modifier = Modifier.fillMaxWidth().weight(1f)) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { content() }
    }
}

@Composable
private fun ColumnScope.ConversationsRoster(state: ConversationsPageState, actions: ConversationsPageActions) {
    if (!actions.browseOnly || actions.hiddenLabel != null) ConversationsFilterRow(state.archiveFilter, actions)
    actions.search?.invoke()
    if (actions.hiddenLabel != null && state.rows.isEmpty()) actions.pageEnd?.invoke()
    val ui = remember { ShellConversationListUi() }
    val panel = actions.conversations
    val sections = remember(state.pinned, state.groups) { conversationSections(state) }
    if (actions.browseOnly) {
        ConversationsRosterList(state, actions, sections, ui)
        return
    }
    LettaRefreshable(refreshing = false, onRefresh = actions.onReload, modifier = Modifier.fillMaxWidth().weight(1f)) {
        ConversationsRosterList(state, actions, sections, ui)
    }
    ShellConversationDialogs(ui, state.rows) { conversationRowActions(it, panel) }
}

@Composable
private fun ConversationsRosterList(
    state: ConversationsPageState,
    actions: ConversationsPageActions,
    sections: List<RosterSection<ShellConversationRowModel>>,
    ui: ShellConversationListUi,
) {
    val verbs = LocalObjectVerbs.current
    val panel = actions.conversations
    val last = state.groups.lastOrNull()?.rows?.lastOrNull() ?: state.pinned.lastOrNull()
    RosterList(
        RosterSpec(
            sections = sections,
            key = ShellConversationRowModel::id,
            selection = RosterSelection(isSelected = ShellConversationRowModel::selected,
                onSelect = { panel.onConversationSelected(it.id) }),
            actions = RosterActions(
                menu = { model, row ->
                    if (actions.browseOnly) actions.rowMenu(model)
                    else model.shellConversationMenu(conversationRowActions(model, panel), ui, row, verbs) + actions.rowMenu(model)
                },
                rename = panel.onRenameConversation?.let(::conversationRename),
            ),
            options = RosterOptions(loading = state.loading, testTag = RosterListTag(ConversationsPageTags.LIST)),
            empty = { LettaEmptyHint(emptyHint(state.archiveFilter), Modifier.padding(LettaDimens.Space.md)) },
        ),
        modifier = Modifier.fillMaxSize(),
    ) { model, row ->
        val rowActions = conversationRowActions(model, panel).copy(allowArchive = !actions.browseOnly)
        if (model == last && actions.pageEnd != null) {
            Column {
                ShellConversationRow(model, rowActions, row, ui)
                actions.pageEnd.invoke()
            }
        } else {
            ShellConversationRow(model, rowActions, row, ui)
        }
    }
}

/** The pinned chats, then one section per agent headed by its name. */
internal fun conversationSections(state: ConversationsPageState): List<RosterSection<ShellConversationRowModel>> =
    listOfNotNull(
        RosterSection("pinned", state.pinned, title = RosterSections.PINNED_TITLE).takeIf { state.pinned.isNotEmpty() },
    ) + state.groups.map { group -> RosterSection("agent-${group.agentId}", group.rows, title = group.agentName) }

private fun conversationRename(rename: (id: String, title: String) -> Unit) = RosterRename<ShellConversationRowModel>(
    titleOf = ShellConversationRowModel::title,
    onRename = { model, title -> rename(model.id, title) },
    // The row's own menu carries "Rename chat".
    menuLabel = null,
    placeholder = CHAT_NAME_PLACEHOLDER,
    fieldTag = ShellConversationTags.RENAME_FIELD,
)

private fun emptyHint(filter: ShellArchiveFilter): String = when (filter) {
    ShellArchiveFilter.Archived -> "No archived chats"
    else -> "No chats yet"
}

/**
 * The one Active / Archived / All filter (archived chats are its Archived segment), then the pointer
 * host's refresh.
 */
@Composable
private fun ConversationsFilterRow(filter: ShellArchiveFilter, actions: ConversationsPageActions) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LettaSegmentedControl(
            choice = LettaSegmentedChoice(
                segments = ShellArchiveFilter.entries.map { LettaSegment(key = it.name, label = it.label) } +
                    listOfNotNull(actions.hiddenLabel?.let { LettaSegment(key = HIDDEN, label = it) }),
                selected = if (actions.showingHidden) HIDDEN else filter.name,
                showCheck = false,
                compact = true,
                tagPrefix = ConversationsPageTags.FILTER_SEGMENT_PREFIX,
            ),
            onSelect = { key ->
                if (key == HIDDEN) actions.onHidden()
                else actions.conversations.onArchiveFilterChange(ShellArchiveFilter.valueOf(key))
            },
            modifier = Modifier.weight(1f).testTag(ConversationsPageTags.FILTER),
        )
        LettaRefreshAction(refreshing = false, onRefresh = actions.onReload, modifier = Modifier.testTag(ConversationsPageTags.REFRESH))
    }
}

private const val HIDDEN = "hidden"
