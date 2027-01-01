package ca.oculair.baken.ui.shell.header

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.home.conversationRecency
import ca.oculair.baken.data.search.ConversationMessageIndex
import ca.oculair.baken.data.search.ConversationMessageReader
import ca.oculair.baken.data.search.IndexedConversation
import ca.oculair.baken.data.search.RecentResult
import ca.oculair.baken.data.search.MessageSearchQuery
import ca.oculair.baken.data.search.MessageSearchSource
import ca.oculair.baken.ui.search.LettaSearchSection
import ca.oculair.baken.ui.search.LettaSearchRow
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.search_catalog_pending
import ca.oculair.baken.sharedui.resources.search_pending
import ca.oculair.baken.sharedui.resources.search_partial
import ca.oculair.baken.sharedui.resources.search_offline
import ca.oculair.baken.sharedui.resources.search_unavailable
import ca.oculair.baken.sharedui.resources.search_incomplete
import ca.oculair.baken.sharedui.resources.search_building
import ca.oculair.baken.data.model.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * The unified search's results for [query] over [sources], the one place the header's search and the
 * command palette get them: while the query covers message text and the
 * sources have a [UnifiedSearchSources.messageSearch], it runs (a short pause after the last
 * keystroke) and its hits join the other sections. A search that fails leaves the message section empty.
 */
@Composable
internal fun rememberUnifiedSearchSections(query: UnifiedSearchQuery, sources: UnifiedSearchSources): List<LettaSearchSection> =
    rememberUnifiedSearch(query, sources).sections

/** The unified search's [sections], and whether the message search is still running for the query. */
@Immutable
internal class UnifiedSearchResults(
    val sections: List<LettaSearchSection>,
    val searchingMessages: Boolean,
    val status: String?,
    val pending: PendingPick?,
    val more: (() -> Unit)? = null,
)

/** Only Enter may wait for the current generation; clicks on retained rows never transfer. */
internal class PendingPick {
    var open: ((LettaSearchRow) -> Unit)? = null
}

/** [rememberUnifiedSearchSections], with whether the message search has yet to answer for the query. */
@Composable
internal fun rememberUnifiedSearch(query: UnifiedSearchQuery, sources: UnifiedSearchSources): UnifiedSearchResults {
    val incomplete = rememberConversationPreparation(query, sources) != null
    val source = rememberBoundMessages(sources.messageSearch, sources.conversations)
    val asked = messageQueryFor(query, sources)
    val pages = remember(query, source, asked) { SearchPages() }
    val answer = pages.answer
    ReadPage(pages, source, asked)
    val pick = remember(query, source, asked) { PendingPick() }
    val metadata = rememberMetadata(query, sources)
    val sections = remember(metadata, pages.hits, sources, query) {
        val messages = query.copy(scopeId = UnifiedSearchKind.Messages.id)
        val rows = metadata.sections
        rows + UnifiedShellSearch.sections(messages, sources, pages.hits)
    }
    val pending = asked != null && source != null && answer == null
    LaunchedEffect(metadata, sections) {
        if (metadata.text == query.text) {
            val action = pick.open
            pick.open = null
            sections.firstOrNull()?.rows?.firstOrNull()?.let { action?.invoke(it) }
        }
    }
    val status = if (metadata.text != query.text && sections.isEmpty()) {
        stringResource(Res.string.search_catalog_pending)
    } else {
        searchStatus(incomplete, asked != null, source, answer)
    }
    val more = pages::requestMore.takeIf { answer?.hasMore() == true && !pages.loading }
    return UnifiedSearchResults(sections, pending, status, pick.takeUnless { metadata.text == query.text }, more)
}

private const val SYNC_CATALOG_LIMIT = 1_000

private class CatalogPage(val sections: List<LettaSearchSection>, val text: String)

@Composable
private fun rememberMetadata(query: UnifiedSearchQuery, sources: UnifiedSearchSources): CatalogPage {
    val previous = remember(sources.messageSearch, sources.prepareConversations, sources.agentId) {
        mutableStateOf(CatalogPage(emptyList(), ""))
    }
    // Keep ordinary catalogs synchronous; larger searches retain rows tagged with the text that produced them.
    val size = sources.conversations.size + sources.agents.size + sources.settings.size +
        sources.canvases.size + sources.destinations.size
    if (query.text.isBlank() || size <= SYNC_CATALOG_LIMIT) {
        val page = remember(query, sources) { CatalogPage(UnifiedShellSearch.sections(query, sources), query.text) }
        androidx.compose.runtime.SideEffect { previous.value = page }
        return page
    }
    var page by remember(query, sources) { mutableStateOf(previous.value) }
    LaunchedEffect(query, sources) {
        val rows = UnifiedShellSearch.metadata(query, sources)
        page = CatalogPage(rows, query.text)
        previous.value = page
    }
    return page
}

@Composable
private fun searchStatus(incomplete: Boolean, requested: Boolean, source: MessageSearchSource?, answer: RecentResult?): String? {
    val preparation = if (incomplete) stringResource(Res.string.search_incomplete) else null
    val messages = when {
        !requested -> null
        source == null -> stringResource(Res.string.search_offline)
        answer == null -> stringResource(Res.string.search_pending)
        answer.building -> stringResource(Res.string.search_building)
        answer.unavailable -> stringResource(Res.string.search_unavailable)
        answer.failedReads > 0 -> stringResource(Res.string.search_partial)
        else -> null
    }
    return listOfNotNull(preparation, messages).joinToString("\n").ifEmpty { null }
}

@Composable
private fun rememberConversationPreparation(query: UnifiedSearchQuery, sources: UnifiedSearchSources): String? {
    val prepare = sources.prepareConversations
    val agent = sources.agentId.takeIf { query.filterToAgent }?.let(::AgentId)
    val requested = shouldPrepareConversations(query)
    val backendError by rememberUpdatedState(sources.conversationPreparationError)
    var failure by remember(prepare, query.text, agent, requested) { mutableStateOf<String?>(null) }
    LaunchedEffect(prepare, query.text, agent, requested) {
        val read = prepare ?: return@LaunchedEffect
        if (!requested) return@LaunchedEffect
        delay(MESSAGE_SEARCH_DEBOUNCE_MILLIS)
        prepareWithRetry(read, agent, { failure = it }) { failure != null || backendError != null }
    }
    if (!requested) return null
    return failure ?: backendError
}

private fun shouldPrepareConversations(query: UnifiedSearchQuery): Boolean =
    query.text.isNotBlank() && query.includes(UnifiedSearchKind.Conversations)

private suspend fun prepareWithRetry(
    prepare: suspend (AgentId?) -> Unit,
    agent: AgentId?,
    report: (String?) -> Unit,
    incomplete: () -> Boolean,
) {
    var retryDelay = PREPARATION_RETRY_MILLIS
    do {
        val failure = runCatching { prepare(agent) }.exceptionOrNull()
        if (failure is CancellationException) throw failure
        report(failure?.let { it.message ?: "Could not prepare conversations" })
        delay(retryDelay)
        retryDelay = (retryDelay * 2).coerceAtMost(MAX_PREPARATION_RETRY_MILLIS)
    } while (incomplete())
}

/**
 * A host-side message index (a [ConversationMessageIndex]) over [conversations], for a backend with no
 * message search of its own (the App Server): it reads the newest conversations through [reader],
 * each again only once its update time (its revision) moves. One per [reader].
 */
@Composable
fun rememberConversationMessageIndex(
    conversations: List<ChatConversationSummary>,
    reader: ConversationMessageReader,
): MessageSearchSource {
    val latest by rememberUpdatedState(conversations)
    return remember(reader) { ConversationMessageIndex(reader, conversations = { indexedNewestFirst(latest) }) }
}

internal fun indexedNewestFirst(conversations: List<ChatConversationSummary>): List<IndexedConversation> =
    conversations
        .sortedByDescending { conversationRecency(it.updatedAtLabel) }
        .map { IndexedConversation(id = it.id, agentId = it.agentId, revision = it.updatedAtLabel) }

/** What the message search is asked for [query], or null when it should not run (no text, or out of scope). */
internal fun messageQueryFor(query: UnifiedSearchQuery, sources: UnifiedSearchSources): MessageSearchQuery? {
    if (query.text.isBlank() || !query.includes(UnifiedSearchKind.Messages)) return null
    return MessageSearchQuery(
        text = query.text.trim(),
        agentId = sources.agentId.takeIf { query.filterToAgent },
        selection = query.message,
    )
}

private suspend fun readMessages(source: MessageSearchSource, query: MessageSearchQuery, previous: RecentResult?): RecentResult {
    val result = runCatching { previous?.more() ?: source.search(query) }
    (result.exceptionOrNull() as? CancellationException)?.let { throw it }
    return result.getOrDefault(RecentResult(failedReads = 1, attemptedReads = 1))
}

private const val MESSAGE_SEARCH_DEBOUNCE_MILLIS = 200L
private const val PREPARATION_RETRY_MILLIS = 1_000L
private const val MAX_PREPARATION_RETRY_MILLIS = 30_000L

internal class SearchPages {
    var page by mutableStateOf(0)
    var loading by mutableStateOf(false)
    var answer by mutableStateOf<RecentResult?>(null)
    var hits by mutableStateOf(emptyList<ca.oculair.baken.data.search.MessageSearchHit>())
    private var generation = 0

    fun start(): Int = ++generation

    fun requestMore() {
        if (loading) return
        loading = true
        page++
    }

    fun publish(ticket: Int, result: RecentResult) {
        if (ticket != generation) return
        hits = hits + result.hits
        answer = result
        loading = false
    }
}

@Composable
private fun ReadPage(pages: SearchPages, source: MessageSearchSource?, asked: MessageSearchQuery?) {
    val answer = pages.answer
    LaunchedEffect(pages, pages.page) {
        if (source == null || asked == null) return@LaunchedEffect
        val generation = pages.start()
        if (answer == null) delay(MESSAGE_SEARCH_DEBOUNCE_MILLIS)
        pages.publish(generation, readMessages(source, asked, answer))
    }
}

/** Non-composable hosts pass a connection descriptor; bind its reader only when the search surface mounts. */
internal interface CatalogMessages : MessageSearchSource {
    @Composable
    fun bind(conversations: List<ChatConversationSummary>): MessageSearchSource
}

@Composable
private fun rememberBoundMessages(source: MessageSearchSource?, conversations: List<ChatConversationSummary>): MessageSearchSource? =
    if (source is CatalogMessages) source.bind(conversations) else source
