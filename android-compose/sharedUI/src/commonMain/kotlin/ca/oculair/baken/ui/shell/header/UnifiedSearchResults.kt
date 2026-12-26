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
import ca.oculair.baken.data.search.MessageSearchHit
import ca.oculair.baken.data.search.MessageSearchQuery
import ca.oculair.baken.data.search.MessageSearchSource
import ca.oculair.baken.ui.search.LettaSearchSection
import ca.oculair.baken.ui.search.LettaSearchRow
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
internal class UnifiedSearchResults(val sections: List<LettaSearchSection>, val searchingMessages: Boolean)

/** [rememberUnifiedSearchSections], with whether the message search has yet to answer for the query. */
@Composable
internal fun rememberUnifiedSearch(query: UnifiedSearchQuery, sources: UnifiedSearchSources): UnifiedSearchResults {
    val preparationError = rememberConversationPreparation(query, sources)
    val messageSearch = sources.messageSearch
    val messageQuery = messageQueryFor(query, sources).takeIf { messageSearch != null }
    var hits by remember { mutableStateOf(MessageHits.None) }
    LaunchedEffect(messageSearch, messageQuery) {
        val asked = messageQuery ?: return@LaunchedEffect
        delay(MESSAGE_SEARCH_DEBOUNCE_MILLIS)
        hits = MessageHits(asked, searchOrEmpty(messageSearch, asked))
    }
    val current = hits.takeIf { it.query == messageQuery }?.hits.orEmpty()
    val sections = remember(query, sources, current) { UnifiedShellSearch.sections(query, sources, current) }
    val searching = messageQuery != null && hits.query != messageQuery
    val shown = withPreparationWarning(sections, preparationError)
    return remember(shown, searching) { UnifiedSearchResults(shown, searching) }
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

private fun withPreparationWarning(sections: List<LettaSearchSection>, failure: String?): List<LettaSearchSection> {
    if (failure == null) return sections
    val warning = LettaSearchRow("conversation-preparation-status", "Some conversations could not be searched", "$failure. Retrying...")
    return sections + LettaSearchSection("Conversation search incomplete", listOf(warning))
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

private fun indexedNewestFirst(conversations: List<ChatConversationSummary>): List<IndexedConversation> =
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

private suspend fun searchOrEmpty(source: MessageSearchSource?, query: MessageSearchQuery): List<MessageSearchHit> {
    source ?: return emptyList()
    val result = runCatching { source.search(query) }
    (result.exceptionOrNull() as? CancellationException)?.let { throw it }
    return result.getOrDefault(emptyList())
}

/** The hits of one message query, so a stale answer never shows under a newer query. */
private class MessageHits(val query: MessageSearchQuery?, val hits: List<MessageSearchHit>) {
    companion object {
        val None = MessageHits(null, emptyList())
    }
}

private const val MESSAGE_SEARCH_DEBOUNCE_MILLIS = 200L
private const val PREPARATION_RETRY_MILLIS = 1_000L
private const val MAX_PREPARATION_RETRY_MILLIS = 30_000L
