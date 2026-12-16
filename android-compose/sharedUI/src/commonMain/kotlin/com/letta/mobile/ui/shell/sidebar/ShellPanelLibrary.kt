package com.letta.mobile.ui.shell.sidebar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.ui.platform.testTag
import com.letta.mobile.ui.components.DisclosureChevron
import androidx.compose.ui.Modifier
import com.letta.mobile.data.lens.WorkPlayLens
import com.letta.mobile.ui.components.LettaChipTab
import com.letta.mobile.ui.components.LettaListRowSpec
import com.letta.mobile.ui.components.LettaMenuItem
import com.letta.mobile.ui.theme.LettaSectionLabel
import com.letta.mobile.ui.components.list.RosterActions
import com.letta.mobile.ui.components.list.RosterList
import com.letta.mobile.ui.components.list.RosterListRow
import com.letta.mobile.ui.components.list.RosterListTag
import com.letta.mobile.ui.components.list.RosterOptions
import com.letta.mobile.ui.components.list.RosterRename
import com.letta.mobile.ui.components.list.RosterRowState
import com.letta.mobile.ui.components.list.RosterRowSlots
import com.letta.mobile.ui.components.list.RosterSection
import com.letta.mobile.ui.components.list.RosterSelection
import com.letta.mobile.ui.components.list.RosterSpec
import com.letta.mobile.ui.shell.ShellRowMenus
import com.letta.mobile.ui.theme.LettaDimens

/** One row of the agent panel's roster: a conversation or a canvas. */
@Immutable
internal sealed interface ShellPanelItem {
    val key: String
    val selected: Boolean

    data class Chat(val model: ShellConversationRowModel) : ShellPanelItem {
        override val key: String get() = "chat-${model.id}"
        override val selected: Boolean get() = model.selected
    }

    data class WorkGroup(val bead: String, val records: List<ShellConversationRowModel>, val expanded: Boolean) : ShellPanelItem {
        override val key: String get() = "work-$bead"
        override val selected: Boolean get() = false
    }

    data class Canvas(val model: ShellCanvasRowModel) : ShellPanelItem {
        override val key: String get() = "canvas-${model.id.value}"
        override val selected: Boolean get() = model.selected
    }
}

/** Human chats, collapsed work groups by bead, then canvases under the panel's filter. */
internal fun shellPanelSections(state: ShellAgentPanelState, expanded: Set<String> = emptySet()): List<RosterSection<ShellPanelItem>> {
    val chats = state.conversations.filter { !it.isInbox && !it.isWork }.map(ShellPanelItem::Chat)
    val work = state.conversations.filter { it.isWork }.groupBy { it.beadLabel }.entries.sortedBy { it.key }.flatMap { (bead, records) ->
        listOf(ShellPanelItem.WorkGroup(bead, records, bead in expanded)) +
            if (bead in expanded) records.map(ShellPanelItem::Chat) else emptyList()
    }
    return listOf(
        RosterSection(key = "chats", items = chats, emptyHint = "No chats"),
        RosterSection(key = "work", items = work, title = "Work conversations".takeIf { work.isNotEmpty() }),
        RosterSection(key = "canvases", items = state.canvases.map(ShellPanelItem::Canvas), title = "Canvases", emptyHint = "No canvases"),
    )
}

/**
 * The conversations under their Active / Archived / All filter, then the canvases: one
 * [RosterList]. A pinned or settled chat that moves glides to its place.
 */
@Composable
internal fun ColumnScope.ShellPanelLibrary(state: ShellAgentPanelState, actions: ShellAgentPanelActions) {
    if (!state.home) state.conversations.firstOrNull { it.isInbox }?.let { inbox ->
        ShellNavRow(
            ShellNavRowModel("Inbox · ${inbox.unreadCount}", Icons.Outlined.Inbox, inbox.selected),
            onClick = { actions.onConversationSelected(inbox.id) },
            modifier = Modifier.testTag("agent-inbox-indicator"),
        )
    }
    LettaSectionLabel(WorkPlayLens.conversationsHeader(state.mode))
    Row(
        modifier = Modifier.padding(start = LettaDimens.Space.xs, top = LettaDimens.Space.hair, bottom = LettaDimens.Space.sm),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        ShellArchiveFilter.entries.forEach { filter ->
            LettaChipTab(text = filter.label, active = state.archiveFilter == filter, onClick = { actions.onArchiveFilterChange(filter) })
        }
    }
    val ui = remember { ShellConversationListUi() }
    var expanded by remember(state.agent.agentId) { mutableStateOf(emptySet<String>()) }
    val sections = remember(state.conversations, state.canvases, expanded) { shellPanelSections(state, expanded) }
    val toggleGroup: (ShellPanelItem) -> Unit = { item ->
        if (item is ShellPanelItem.WorkGroup) {
            expanded = if (item.bead in expanded) expanded - item.bead else expanded + item.bead
        } else openPanelItem(item, actions)
    }
    RosterList(
        RosterSpec(
            sections = sections,
            key = ShellPanelItem::key,
            selection = RosterSelection(isSelected = ShellPanelItem::selected, onSelect = toggleGroup),
            actions = RosterActions(
                menu = { item, row -> panelItemMenu(item, row, actions, ui) },
                rename = actions.onRenameConversation?.let(::chatRename),
            ),
            options = RosterOptions(testTag = RosterListTag(ShellAgentPanelTags.LIBRARY)),
        ),
        modifier = Modifier.fillMaxWidth().weight(1f),
    ) { item, row -> ShellPanelItemRow(item, row, actions, ui) }
    ShellConversationDialogs(ui, state.conversations) { conversationRowActions(it, actions) }
}

@Composable
private fun ShellPanelItemRow(item: ShellPanelItem, row: RosterRowState, actions: ShellAgentPanelActions, ui: ShellConversationListUi) {
    when (item) {
        is ShellPanelItem.Chat -> ShellConversationRow(item.model, conversationRowActions(item.model, actions), row, ui)
        is ShellPanelItem.WorkGroup -> RosterListRow(
            spec = LettaListRowSpec(title = "${item.bead} (${item.records.size})"),
            row = row,
            slots = RosterRowSlots(leading = {
                DisclosureChevron(
                    expanded = item.expanded,
                    contentDescription = if (item.expanded) "Collapse work group" else "Expand work group",
                )
            }),
        )
        is ShellPanelItem.Canvas -> ShellCanvasRow(item.model, row, canvasArchiveToggle(item.model, actions))
    }
}

private fun openPanelItem(item: ShellPanelItem, actions: ShellAgentPanelActions) {
    when (item) {
        is ShellPanelItem.Chat -> actions.onConversationSelected(item.model.id)
        is ShellPanelItem.WorkGroup -> Unit
        is ShellPanelItem.Canvas -> actions.onOpenCanvas(item.model.id)
    }
}

private fun panelItemMenu(
    item: ShellPanelItem,
    row: RosterRowState,
    actions: ShellAgentPanelActions,
    ui: ShellConversationListUi,
): List<LettaMenuItem> = when (item) {
    is ShellPanelItem.Chat -> shellConversationMenu(item.model, conversationRowActions(item.model, actions), ui, row)
    is ShellPanelItem.WorkGroup -> emptyList()
    is ShellPanelItem.Canvas -> ShellRowMenus.canvas(item.model.archived, canvasArchiveToggle(item.model, actions))
}

/** Rename in place: the chat's own menu entry ("Rename chat") opens it, as F2 does. */
private fun chatRename(rename: (id: String, title: String) -> Unit) = RosterRename<ShellPanelItem>(
    titleOf = { (it as? ShellPanelItem.Chat)?.model?.title.orEmpty() },
    onRename = { item, title -> (item as? ShellPanelItem.Chat)?.let { rename(it.model.id, title) } },
    menuLabel = null,
    placeholder = CHAT_NAME_PLACEHOLDER,
    fieldTag = ShellConversationTags.RENAME_FIELD,
    canRename = { it is ShellPanelItem.Chat },
)

private fun canvasArchiveToggle(canvas: ShellCanvasRowModel, actions: ShellAgentPanelActions): (() -> Unit)? =
    actions.onArchiveCanvas?.let { archive -> { archive(canvas.id, !canvas.archived) } }

/** One conversation's actions, bound to it. */
internal fun conversationRowActions(conversation: ShellConversationRowModel, actions: ShellAgentPanelActions) =
    ShellConversationRowActions(
        onArchiveToggle = { actions.onArchiveConversation(conversation.id, !conversation.archived) },
        onDelete = { actions.onDeleteConversation(conversation.id) },
        deleteBehavior = actions.deleteBehavior,
        onRename = actions.onRenameConversation?.let { rename -> { title -> rename(conversation.id, title) } },
        onPinToggle = actions.onPinConversation?.let { pin -> { pin(conversation.id, !conversation.pinned) } },
        marks = actions.conversationMarks,
        onFork = actions.onForkConversation?.let { fork -> { name -> fork(conversation.id, name) } },
    )
