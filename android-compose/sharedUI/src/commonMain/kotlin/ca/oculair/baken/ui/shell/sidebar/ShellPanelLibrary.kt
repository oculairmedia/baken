package ca.oculair.baken.ui.shell.sidebar

import ca.oculair.baken.ui.components.LocalObjectVerbs
import ca.oculair.baken.ui.components.ObjectVerbMenus

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.launch
import ca.oculair.baken.data.lens.WorkPlayLens
import ca.oculair.baken.ui.components.choice.LettaSegment
import ca.oculair.baken.ui.components.choice.LettaSegmentedChoice
import ca.oculair.baken.ui.components.choice.LettaSegmentedControl
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.ui.components.motion.LettaPanelMotion
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion
import ca.oculair.baken.ui.components.list.RosterActions
import ca.oculair.baken.ui.components.list.RosterLayout
import ca.oculair.baken.ui.components.list.RosterList
import ca.oculair.baken.ui.components.list.RosterListTag
import ca.oculair.baken.ui.components.list.RosterOptions
import ca.oculair.baken.ui.components.list.RosterRename
import ca.oculair.baken.ui.components.list.RosterRowState
import ca.oculair.baken.ui.components.list.RosterSection
import ca.oculair.baken.ui.components.list.RosterSections
import ca.oculair.baken.ui.components.list.RosterSelection
import ca.oculair.baken.ui.components.list.RosterSpec
import ca.oculair.baken.ui.components.list.rememberRosterListState
import ca.oculair.baken.ui.shell.ShellRowMenus
import ca.oculair.baken.ui.theme.LettaDimens

/** One row of the agent panel's roster: a conversation or a canvas. */
@Immutable
internal sealed interface ShellPanelItem {
    val key: String
    val selected: Boolean

    data class Chat(val model: ShellConversationRowModel) : ShellPanelItem {
        override val key: String get() = "chat-${model.id}"
        override val selected: Boolean get() = model.selected
    }

    /** Selected while open in a pane, or while it is the board mounted for the conversation on screen. */
    data class Canvas(val model: ShellCanvasRowModel) : ShellPanelItem {
        override val key: String get() = "canvas-${model.id.value}"
        override val selected: Boolean get() = model.selected || model.mounted
    }
}

/**
 * The library's sections: the conversations (the pinned ones under "Pinned", the rest under the
 * lens's recent header), then the canvases, which end their header with [canvasHeaderEnd] (New
 * canvas) when the host has one. With [onJump] and a conversation to scroll past, the first
 * conversation header ends with the jump to the canvases; [onJump] gets the Canvases header's line.
 */
internal fun shellPanelSections(
    state: ShellAgentPanelState,
    canvasHeaderEnd: (@Composable () -> Unit)? = null,
    onJump: ((line: Int) -> Unit)? = null,
): List<RosterSection<ShellPanelItem>> {
    val canvases = RosterSection<ShellPanelItem>(
        key = CANVASES_SECTION,
        items = state.canvases.map(ShellPanelItem::Canvas),
        title = "Canvases",
        emptyHint = "No canvases",
        headerEnd = canvasHeaderEnd,
    )
    val sections = chatSections(state) + canvases
    val line = canvasesLine(sections)
    if (onJump == null || state.conversations.isEmpty() || line < 0) return sections
    val jump: @Composable () -> Unit = { CanvasJumpButton { onJump(line) } }
    return listOf(sections.first().copy(headerEnd = jump)) + sections.drop(1)
}

/**
 * The conversations in two groups: the pinned ones under "Pinned", then the rest under the lens's
 * header ("Recent", "Scenes"). A group with no rows is left out, so a caption only ever sits over
 * rows, except with no conversations at all: then the recent group says there are none.
 */
private fun chatSections(state: ShellAgentPanelState): List<RosterSection<ShellPanelItem>> {
    val (pinned, rest) = state.conversations.map(ShellPanelItem::Chat).partition { it.model.pinned }
    val recent = RosterSection<ShellPanelItem>(
        key = CHATS_SECTION,
        items = rest,
        title = WorkPlayLens.conversationsHeader(state.mode),
        emptyHint = "No chats",
    )
    val pinnedGroup = RosterSection<ShellPanelItem>(key = PINNED_CHATS_SECTION, items = pinned, title = RosterSections.PINNED_TITLE)
    return when {
        pinned.isEmpty() -> listOf(recent)
        rest.isEmpty() -> listOf(pinnedGroup)
        else -> listOf(pinnedGroup, recent)
    }
}

private const val CHATS_SECTION = "chats"
private const val PINNED_CHATS_SECTION = "chats-pinned"

/** Where the Canvases header sits in the one list, for the jump; -1 when it is not drawn. */
internal fun canvasesLine(sections: List<RosterSection<ShellPanelItem>>): Int =
    RosterLayout.of(sections, key = ShellPanelItem::key).lines.indexOfFirst { it.key == "section:$CANVASES_SECTION" }

/**
 * The library's place in the panel, filling the height above Settings. While Home is open it gives
 * way to the page's own recent list (it fades out, and fades quickly back in when an agent opens);
 * the place stays, so Settings keeps to the bottom.
 */
@Composable
internal fun ShellPanelLibrarySlot(state: ShellAgentPanelState, actions: ShellAgentPanelActions, modifier: Modifier = Modifier) {
    Box(modifier) {
        val reduced = LocalLettaReducedMotion.current
        AnimatedVisibility(
            visible = !state.home,
            enter = if (reduced) EnterTransition.None else LibraryEnter,
            exit = if (reduced) ExitTransition.None else LibraryExit,
        ) {
            Column(Modifier.fillMaxSize()) { ShellPanelLibrary(state, actions) }
        }
    }
}

private val LibraryEnter = fadeIn(tween(LettaPanelMotion.FADE_IN_MILLIS))
private val LibraryExit = fadeOut(tween(LettaPanelMotion.FADE_OUT_MILLIS))

/**
 * The Active / Archived / All filter, then the conversations (pinned, then recent) and the canvases:
 * one [RosterList]. A pinned or settled chat that moves glides to its place. With a conversation on
 * screen a canvas pick mounts it for that conversation ([ShellCanvasPicks]: in place in canvas mode,
 * and opened as before too in chat mode); the mounted one is marked current and offers the way back
 * to the conversation's own canvas (the Canvases header offers it when the mounted canvas has no
 * row). A canvas's menu can open it in a side panel without mounting it.
 */
@Composable
internal fun ColumnScope.ShellPanelLibrary(state: ShellAgentPanelState, actions: ShellAgentPanelActions) {
    val picker = rememberCanvasMountState()
    val picks = rememberCanvasPicks(actions)
    val canvases = remember(state.canvases, picker) { markMounted(state.canvases, picker) }
    val wayBack = remember(canvases, picker, picks) { strayWayBack(canvases, picker, picks) }
    val rosterState = rememberRosterListState()
    val scope = rememberCoroutineScope()
    val sections = remember(state.conversations, state.mode, canvases, actions.onNewCanvas, wayBack, rosterState) {
        val jump: (Int) -> Unit = { line -> scope.launch { rosterState.lazy.animateScrollToItem(line) } }
        shellPanelSections(state.copy(canvases = canvases), canvasHeaderEnd(actions.onNewCanvas, wayBack), jump)
    }
    ShellLibraryFilter(state, actions)
    val verbs = LocalObjectVerbs.current
    val ui = remember { ShellConversationListUi() }
    val rows = ShellPanelRows(actions, picks, ui, rememberCanvasMenu(picker, actions))
    RosterList(
        RosterSpec(
            sections = sections,
            key = ShellPanelItem::key,
            selection = RosterSelection(isSelected = ShellPanelItem::selected, onSelect = rows::open),
            actions = RosterActions(
                menu = { item, row -> item.panelItemMenu(row, rows, verbs) },
                rename = actions.onRenameConversation?.let(::chatRename),
            ),
            options = RosterOptions(testTag = RosterListTag(ShellAgentPanelTags.LIBRARY)),
        ),
        modifier = Modifier.fillMaxWidth().weight(1f),
        state = rosterState,
    ) { item, row -> ShellPanelItemRow(item, row, rows) }
    ShellConversationDialogs(ui, state.conversations) { conversationRowActions(it, actions) }
}

/**
 * The Active / Archived / All filter: one segmented control across the panel's width, every label
 * whole. While the Conversations page is open it carries the filter itself, so this one fades away.
 */
@Composable
private fun ColumnScope.ShellLibraryFilter(state: ShellAgentPanelState, actions: ShellAgentPanelActions) {
    val reduced = LocalLettaReducedMotion.current
    AnimatedVisibility(
        visible = !state.conversationsPage,
        enter = if (reduced) EnterTransition.None else FilterEnter,
        exit = if (reduced) ExitTransition.None else FilterExit,
    ) {
        LettaSegmentedControl(
            choice = LettaSegmentedChoice(
                segments = ShellArchiveFilter.entries.map { LettaSegment(key = it.name, label = it.label) },
                selected = state.archiveFilter.name,
                showCheck = false,
                tagPrefix = ShellAgentPanelTags.FILTER_SEGMENT_PREFIX,
                compact = true,
            ),
            onSelect = { key -> actions.onArchiveFilterChange(ShellArchiveFilter.valueOf(key)) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = LettaDimens.Space.xs, bottom = LettaDimens.Space.sm)
                .testTag(ShellAgentPanelTags.FILTER),
        )
    }
}

private val FilterEnter = fadeIn(tween(LettaPanelMotion.FADE_IN_MILLIS)) +
    expandVertically(tween(LettaPanelMotion.FADE_IN_MILLIS), expandFrom = Alignment.Top)
private val FilterExit = fadeOut(tween(LettaPanelMotion.FADE_OUT_MILLIS)) +
    scaleOut(tween(LettaPanelMotion.EXIT_MILLIS, easing = LettaPanelMotion.exitEasing), targetScale = LettaPanelMotion.SCALE_FROM) +
    shrinkVertically(tween(LettaPanelMotion.EXIT_MILLIS, easing = LettaPanelMotion.exitEasing), shrinkTowards = Alignment.Top)

/** What the library's rows do: the host's actions, the window's canvas picks, and the list's dialogs. */
private class ShellPanelRows(
    val actions: ShellAgentPanelActions,
    val picks: ShellCanvasPicks,
    val ui: ShellConversationListUi,
    val menu: ShellCanvasMenu,
) {
    fun open(item: ShellPanelItem) {
        when (item) {
            is ShellPanelItem.Chat -> actions.onConversationSelected(item.model.id)
            is ShellPanelItem.Canvas -> picks.open(item.model.id)
        }
    }

    /** The mounted row's way back to the conversation's own canvas; null on every other row. */
    fun useOwn(canvas: ShellCanvasRowModel): (() -> Unit)? =
        menu.own?.takeIf { canvas.mounted && menu.useOwnLabel != null }?.let { own -> { picks.useOwn(own) } }

    /** A canvas's menu entries before archive: the mounted row's way back, then "Open in side panel" where offered. */
    fun menuExtras(canvas: ShellCanvasRowModel): List<LettaMenuItem> = listOfNotNull(useOwnItem(canvas), paneItem(canvas))

    private fun useOwnItem(canvas: ShellCanvasRowModel): LettaMenuItem? =
        useOwn(canvas)?.let { action -> menu.useOwnLabel?.let { LettaMenuItem(it, onClick = action) } }

    private fun paneItem(canvas: ShellCanvasRowModel): LettaMenuItem? =
        menu.paneLabel?.takeIf { canvas.id !in menu.notForPane }?.let { LettaMenuItem(it) { picks.openInPane(canvas.id) } }
}

@Composable
private fun ShellPanelItemRow(item: ShellPanelItem, row: RosterRowState, rows: ShellPanelRows) {
    when (item) {
        is ShellPanelItem.Chat -> ShellConversationRow(item.model, conversationRowActions(item.model, rows.actions), row, rows.ui)
        is ShellPanelItem.Canvas -> ShellCanvasRow(
            item.model, row, ShellCanvasRowActions(canvasArchiveToggle(item.model, rows.actions), rows.useOwn(item.model)),
        )
    }
}

private fun ShellPanelItem.panelItemMenu(row: RosterRowState, rows: ShellPanelRows, verbs: ObjectVerbMenus?): List<LettaMenuItem> =
    when (this) {
        is ShellPanelItem.Chat -> model.shellConversationMenu(conversationRowActions(model, rows.actions), rows.ui, row, verbs)
        is ShellPanelItem.Canvas -> ShellRowMenus.canvas(model.archived, canvasArchiveToggle(model, rows.actions), rows.menuExtras(model))
    }

/** Rename in place: the chat's own menu entry ("Rename chat") opens it, as F2 does. */
private fun chatRename(rename: (id: String, title: String) -> Unit) = RosterRename<ShellPanelItem>(
    titleOf = { (it as? ShellPanelItem.Chat)?.model?.title.orEmpty() },
    onRename = { item, title -> (item as? ShellPanelItem.Chat)?.let { rename(it.model.id, title) } },
    menuLabel = null,
    placeholder = CHAT_NAME_PLACEHOLDER,
    fieldTag = ShellConversationTags.RENAME_FIELD,
    canRename = { it is ShellPanelItem.Chat && it.model.divergence?.synthetic != true },
)

private fun canvasArchiveToggle(canvas: ShellCanvasRowModel, actions: ShellAgentPanelActions): (() -> Unit)? =
    actions.onArchiveCanvas?.let { archive -> { archive(canvas.id, !canvas.archived) } }

/** One conversation's actions, bound to it. */
internal fun conversationRowActions(conversation: ShellConversationRowModel, actions: ShellAgentPanelActions) =
    ShellConversationRowActions(
        onArchiveToggle = { actions.onArchiveConversation(conversation.id, !conversation.archived) },
        onDelete = { actions.onDeleteConversation(conversation.id) },
        deleteBehavior = actions.deleteBehavior,
        onRename = actions.onRenameConversation
            ?.takeIf { conversation.divergence?.synthetic != true }
            ?.let { rename -> { title -> rename(conversation.id, title) } },
        marks = actions.conversationMarks,
        onFork = actions.onForkConversation?.let { fork -> { name -> fork(conversation.id, name) } },
        allowArchive = conversation.divergence?.synthetic != true,
        onOpenOtherLine = conversation.divergence?.let { line -> { actions.onConversationSelected(line.otherId) } },
        onOpenConversation = actions.onConversationSelected,
    )
