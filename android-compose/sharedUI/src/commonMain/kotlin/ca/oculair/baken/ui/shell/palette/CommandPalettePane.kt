package ca.oculair.baken.ui.shell.palette

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import ca.oculair.baken.ui.shell.header.PendingPick
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.data.search.MessageSearchSelection
import ca.oculair.baken.ui.components.LettaEmptyHint
import ca.oculair.baken.ui.components.foundation.LettaDivider
import ca.oculair.baken.ui.components.foundation.LettaKbd
import ca.oculair.baken.ui.components.picker.LettaPicker
import ca.oculair.baken.ui.components.picker.LettaPickerSpec
import ca.oculair.baken.ui.components.picker.PickMode
import ca.oculair.baken.ui.components.picker.PickerCallbacks
import ca.oculair.baken.ui.components.picker.PickerEmpty
import ca.oculair.baken.ui.components.picker.PickerItem
import ca.oculair.baken.ui.components.picker.PickerLoad
import ca.oculair.baken.ui.components.picker.PickerPane
import ca.oculair.baken.ui.components.picker.PickerSearch
import ca.oculair.baken.ui.components.picker.PickerSection
import ca.oculair.baken.ui.components.picker.PickerSlots
import ca.oculair.baken.ui.components.picker.PickerTags
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.search.LettaSearchChipRows
import ca.oculair.baken.ui.search.LettaSearchRow
import ca.oculair.baken.ui.search.LettaSearchRowLeading
import ca.oculair.baken.ui.search.LettaSearchSection
import ca.oculair.baken.ui.search.messageSearchChipRows
import ca.oculair.baken.ui.shell.header.UnifiedSearchHit
import ca.oculair.baken.ui.shell.header.UnifiedSearchKind
import ca.oculair.baken.ui.shell.header.UnifiedSearchQuery
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources
import ca.oculair.baken.ui.shell.header.UnifiedSearchSurface
import ca.oculair.baken.ui.shell.header.MORE_MESSAGES
import ca.oculair.baken.ui.shell.header.withMore
import ca.oculair.baken.ui.shell.header.UnifiedShellSearch
import ca.oculair.baken.ui.shell.header.rememberUnifiedSearch
import ca.oculair.baken.ui.theme.LettaDimens

/** Test tags of the command palette and the quick-query bar. */
internal object CommandPaletteTags {
    const val PANE = "command-palette"
    const val SEARCH = "command-palette-search"
    const val ROW_PREFIX = "command-palette-row-"
    const val QUICK_QUERY = "quick-query"
    const val AMBIENT = "quick-query-ambient"
    const val SEARCHING = "command-palette-searching"
    const val KEYS = "command-palette-keys"
}

internal val PaletteTags = PickerTags(search = CommandPaletteTags.SEARCH, rowPrefix = CommandPaletteTags.ROW_PREFIX)

/**
 * The palette's results: the unified search's ([UnifiedShellSearch], the header's model) for
 * [query] on the palette surface (conversations, message text, agents, destinations), as picker
 * sections. The palette never narrows to the focused agent: it is how you reach the others.
 */
@Composable
internal fun rememberPaletteSections(
    sources: UnifiedSearchSources,
    query: String,
    recent: PaletteRecent? = null,
    message: MessageSearchSelection = MessageSearchSelection(),
): List<PickerSection<LettaSearchRow>> = rememberPaletteResults(sources, query, recent, message).sections

/** The palette's [sections], and whether message text is still being searched for the query. */
@Immutable
internal class PaletteResults(
    val sections: List<PickerSection<LettaSearchRow>>,
    val searchingMessages: Boolean,
    val status: String?,
    val pending: PendingPick?,
    private val more: (() -> Unit)? = null,
) {
    fun loadMore(row: LettaSearchRow): Boolean {
        if (row.id != MORE_MESSAGES) return false
        more?.invoke()
        return true
    }

    fun deferEnter(event: KeyEvent, open: (LettaSearchRow) -> Unit): Boolean {
        if (event.type != KeyEventType.KeyDown || event.key !in ENTER_KEYS) return false
        if (event.isCtrlPressed) return true
        if (pending == null) return false
        pending.open = open
        return true
    }
}

/** [rememberPaletteSections], with whether the message search has yet to answer. */
@Composable
internal fun rememberPaletteResults(
    sources: UnifiedSearchSources,
    query: String,
    recent: PaletteRecent? = null,
    message: MessageSearchSelection = MessageSearchSelection(),
): PaletteResults {
    val asked = UnifiedSearchQuery(query, filterToAgent = false, surface = UnifiedSearchSurface.Palette, message = message)
    val unified = rememberUnifiedSearch(asked, sources)
    val rows = unified.sections.withMore(unified.more)
    val sections = remember(rows, recent, sources) { paletteSections(rows, recent, sources) }
    return PaletteResults(sections, unified.searchingMessages, unified.status, unified.pending, unified.more)
}

/** [sections] as picker sections; with [recent] the first agents also head the list while nothing is typed. */
internal fun paletteSections(sections: List<LettaSearchSection>, recent: PaletteRecent?,
    sources: UnifiedSearchSources): List<PickerSection<LettaSearchRow>> {
    val groups = sections.map { section ->
        PickerSection(section.title, section.title, section.rows.map { it.toPickerItem(section.title) })
    }
    recent ?: return groups
    val agents = UnifiedShellSearch.sections(UnifiedSearchQuery("",
        surface = UnifiedSearchSurface.Palette, scopeId = UnifiedSearchKind.Agents.id), sources)
        .flatMap { it.rows }
        .take(recent.limit)
    if (agents.isEmpty()) return groups
    return listOf(PickerSection.recent(recent.title, agents.map { it.toPickerItem("recent") })) + groups
}

/** A recent section of up to [limit] agents titled [title]. */
internal data class PaletteRecent(val title: String, val limit: Int)

private fun LettaSearchRow.toPickerItem(prefix: String): PickerItem<LettaSearchRow> =
    PickerItem(key = "$prefix-$id", value = this, title = label, trailing = sublabel ?: meta)

/** What a picked palette row opens. */
internal fun PickerItem<LettaSearchRow>.hit(): UnifiedSearchHit? = UnifiedShellSearch.hitOf(value)

/** A palette row's leading glyph: the unified search's own (the agent's avatar, or a destination's arrow). */
@Composable
internal fun PaletteRowLeading(row: LettaSearchRow) = LettaSearchRowLeading(row.leading, row.label)

/**
 * The Cmd/Ctrl-K command palette: [LettaPicker] in command mode over the
 * unified search (one index and ranking with the header's search), in a
 * modal pane (a dialog on a desktop pointer, a sheet on touch). The search takes the caret on open;
 * Enter runs the highlighted row, which goes to [onOpen].
 *
 * While message text is still being searched it says so under the search (the other results show
 * meanwhile), and an empty list says what was searched for and what can be. On a pointer host its
 * foot names the keys it answers to.
 */
@Composable
internal fun CommandPalettePane(sources: UnifiedSearchSources, onOpen: (UnifiedSearchHit) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var message by remember { mutableStateOf(MessageSearchSelection()) }
    val results = rememberPaletteResults(sources, query, message = message)
    val chips = messageSearchChipRows(sources.messageCapabilities, message) { message = it }
    val open: (LettaSearchRow) -> Unit = { row ->
        if (!results.loadMore(row)) {
            UnifiedShellSearch.hitOf(row)?.let(onOpen)
            onDismiss()
        }
    }
    val pointer = LocalLettaHost.current.input == LettaInput.Pointer
    LettaPicker(
        spec = LettaPickerSpec(
            sections = results.sections,
            query = query,
            mode = PickMode.Command,
            filterLocally = false,
            search = PickerSearch(COMMAND_PALETTE_PLACEHOLDER),
            load = if (results.searchingMessages) PickerLoad.Loading else PickerLoad.Ready,
            empty = results.status?.let { PickerEmpty(it) } ?: paletteEmpty(query, results.searchingMessages),
            tags = PaletteTags,
        ),
        callbacks = PickerCallbacks(
            onQuery = { query = it },
            onPick = { picked -> if (results.pending == null) open(picked.value) },
            onKey = { event, _ -> results.deferEnter(event, open) },
            onDismiss = onDismiss,
        ),
        pane = PickerPane(testTag = CommandPaletteTags.PANE),
        slots = PickerSlots(
            leading = { PaletteRowLeading(it.value) },
            header = { LettaSearchChipRows(chips) },
            footer = {
                if (results.sections.isNotEmpty()) results.status?.let { PaletteSearching(it) }
                if (pointer) PaletteKeys()
            },
        ),
    )
}

/** What an empty palette says: what to type, that messages are still being searched, or that nothing matched. */
internal fun paletteEmpty(query: String, searchingMessages: Boolean): PickerEmpty = when {
    query.isBlank() -> PickerEmpty(PALETTE_EMPTY_START, PALETTE_EMPTY_HINT)
    searchingMessages -> PickerEmpty(PALETTE_SEARCHING)
    else -> PickerEmpty(paletteNoMatch(query), PALETTE_EMPTY_HINT)
}

private fun paletteNoMatch(query: String): String = "No matches for “${query.trim()}”"

/**
 * The line under the search while message text is still being searched, announced politely. The picker's
 * own busy bar (its loading state) shows the progress; with nothing else matched, the empty state says it.
 */
@Composable
private fun PaletteSearching(status: String) {
    LettaEmptyHint(
        status,
        Modifier
            .padding(horizontal = LettaDimens.Space.lg)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(CommandPaletteTags.SEARCHING),
    )
}

/** The palette's foot on a pointer host: the keys it answers to, each as a key cap. */
@Composable
private fun PaletteKeys() {
    LettaDivider()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.sm)
            .testTag(CommandPaletteTags.KEYS),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PALETTE_KEYS.forEach { (keys, action) -> KeyHint(keys, action) }
    }
}

@Composable
private fun KeyHint(keys: List<String>, action: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs), verticalAlignment = Alignment.CenterVertically) {
        keys.forEach { LettaKbd(it) }
        Text(action, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val PALETTE_KEYS: List<Pair<List<String>, String>> = listOf(
    listOf("↑", "↓") to "to move",
    listOf("Enter") to "to open",
    listOf("Esc") to "to close",
)

private const val PALETTE_SEARCHING = "Searching messages…"
private const val PALETTE_EMPTY_START = "Search for anything"
private const val PALETTE_EMPTY_HINT = "Conversations, message text, agents and pages"

private const val COMMAND_PALETTE_PLACEHOLDER = "Search conversations, messages, agents and pages"
