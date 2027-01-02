package ca.oculair.baken.ui.markdown

import androidx.compose.runtime.staticCompositionLocalOf
import com.mikepenz.markdown.model.State
import kotlin.jvm.JvmInline

/** A markdown text (a whole message, or one block's source) as the settled parses key it. */
@JvmInline
value class MarkdownSource(val text: String)

/**
 * The parses of settled texts, kept outside the rows (rows leave composition as they scroll away),
 * newest last and at most [capacity] of each kind: the shared renderer's parse, the rich renderer's
 * block document, and its tables. One per chat page, created by the page with its scroll position
 * and provided through [LocalSettledMarkdownParses]; it lives as long as that page's conversation.
 * Composition reads and writes it on the UI thread only. A streaming text is never kept: it changes
 * every token.
 */
internal class SettledMarkdownParses(private val capacity: Int = SETTLED_MARKDOWN_PARSES) {
    private val parses = KeptBySource<Settled>(capacity)
    private val documents = KeptBySource<StreamingMarkdownDocument>(capacity)
    private val tables = KeptBySource<ParsedMarkdownTable>(capacity)

    operator fun get(source: MarkdownSource): State.Success? = parses[ParseKey(source)]?.parsed

    operator fun contains(source: MarkdownSource): Boolean = ParseKey(source) in parses

    /** Store the parse and its resolved links together so they cannot be evicted separately. */
    fun settled(key: ParseKey): Settled? = parses[key]

    fun keep(key: ParseKey, parsed: State.Success, links: Map<String, String>) {
        parses.keep(key, Settled(parsed, links))
    }

    fun document(source: MarkdownSource): StreamingMarkdownDocument? = document(ParseKey(source))

    fun document(key: ParseKey): StreamingMarkdownDocument? = documents[key]

    fun keepDocument(source: MarkdownSource, document: StreamingMarkdownDocument) = keepDocument(ParseKey(source), document)

    fun keepDocument(key: ParseKey, document: StreamingMarkdownDocument) = documents.keep(key, document)

    /** A table block's parse, by its source, when it was kept. */
    fun table(source: MarkdownSource): ParsedMarkdownTable? = tables[ParseKey(source)]

    fun keepTable(source: MarkdownSource, table: ParsedMarkdownTable) = tables.keep(ParseKey(source), table)
}

/** Only split parts inherit definitions outside their own text. */
internal data class ParseKey(val source: MarkdownSource, val inherited: Map<String, String>? = null)

internal data class Settled(val parsed: State.Success, val links: Map<String, String>)

/** Values by their source, least-recently-used first, the oldest dropped past [capacity]. */
private class KeptBySource<V : Any>(private val capacity: Int) {
    private val kept = LinkedHashMap<ParseKey, V>()

    operator fun get(source: ParseKey): V? {
        val value = kept.remove(source) ?: return null
        kept[source] = value
        return value
    }

    operator fun contains(source: ParseKey): Boolean = source in kept

    fun keep(source: ParseKey, value: V) {
        kept.remove(source)
        kept[source] = value
        while (kept.size > capacity) kept.remove(kept.keys.first())
    }
}

/** The chat page's [SettledMarkdownParses]; null (outside a chat page) parses every time, as before. */
internal val LocalSettledMarkdownParses = staticCompositionLocalOf<SettledMarkdownParses?> { null }

/** How many settled parses of each kind a page keeps: a long conversation's worth of rows to scroll back through. */
private const val SETTLED_MARKDOWN_PARSES = 512
