package ca.oculair.baken.ui.markdown

/**
 * Streaming markdown parsing utilities extracted from StreamingMarkdownText.kt.
 *
 * This file contains all pure Kotlin utility and parsing functions for
 * streaming markdown boundary detection, block splitting, and table parsing.
 */

data class StreamingMarkdownPartition(
    val committedBlocks: List<MarkdownBlock>,
    val activeTail: String,
)

internal data class StreamingMarkdownRenderPlan(
    val committedBlocks: List<MarkdownBlock>,
    val activeTail: String,
)

data class ParsedMarkdownTable(
    val header: List<String>,
    val rows: List<ParsedTableRow>,
    val alignments: List<ParsedTableColumnAlignment>,
    val columnWidths: List<Int>,
)

data class ParsedTableRow(
    val key: String,
    val cells: List<String>,
)

enum class ParsedTableColumnAlignment {
    Start,
    Center,
    End,
}

/**
 * One renderable block emitted by [splitMarkdownBlocks]. The [key] is
 * stable across recompositions for any block whose [text] hasn't changed,
 * so wrapping the renderer in `key(block.key) { ... }` lets Compose
 * skip-recompose unchanged blocks during streaming. [text] is the raw
 * markdown source for the block (suitable input to [MarkdownText]).
 */
data class MarkdownBlock(val key: String, val text: String)

internal fun StreamingMarkdownPartition.deferTrailingBoundaryCommit(displayed: String): StreamingMarkdownPartition {
    if (activeTail.isNotEmpty() || committedBlocks.isEmpty()) return this
    if (!displayed.endsWith("\n\n")) return this

    val last = committedBlocks.last()
    if (last.text.looksLikeMarkdownTable()) return this
    return StreamingMarkdownPartition(
        committedBlocks = committedBlocks.dropLast(1),
        activeTail = last.text,
    )
}

fun String.looksLikeMarkdownTable(): Boolean {
    val lines = lineSequence().filter { it.isNotBlank() }.toList()
    if (lines.size < 2) return false
    if (!lines[0].contains('|')) return false
    return lineLooksLikeTableSeparator(lines[1], 0, lines[1].length)
}

internal fun String.looksLikeTableRowTail(): Boolean {
    val line = lineSequence().firstOrNull { it.isNotBlank() } ?: return false
    return line.contains('|')
}

internal fun String.ensureTrailingNewline(): String {
    return if (endsWith('\n')) this else "$this\n"
}

internal fun lineHasPipe(text: String, start: Int, end: Int): Boolean {
    for (j in start until end) {
        if (text[j] == '|') return true
    }
    return false
}

private fun consumeOptionalTrailingColon(text: String, start: Int, end: Int): Int =
    if (start < end && text[start] == ':') start + 1 else start

internal fun lineLooksLikeTableSeparator(text: String, start: Int, end: Int): Boolean {
    val line = text.substring(start, end).trim()
    if (!line.contains('|')) return false
    val cells = line.removePrefix("|").removeSuffix("|").split('|')
    return cells.isNotEmpty() && cells.all(::isTableSeparatorCell)
}

private fun isTableSeparatorCell(cell: String): Boolean {
    val trimmed = cell.trim()
    val dashStart = if (trimmed.startsWith(':')) 1 else 0
    var dashEnd = dashStart
    while (dashEnd < trimmed.length && trimmed[dashEnd] == '-') dashEnd++
    val cellEnd = consumeOptionalTrailingColon(trimmed, dashEnd, trimmed.length)
    return dashEnd > dashStart && cellEnd == trimmed.length
}

internal fun splitMarkdownTableRow(line: String): List<String> {
    val trimmed = line.trim()
    val start = if (trimmed.startsWith('|')) 1 else 0
    val end = if (trimmed.endsWith('|') && trimmed.length > start) trimmed.length - 1 else trimmed.length
    if (start >= end) return emptyList()

    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var escaped = false
    for (i in start until end) {
        val c = trimmed[i]
        when {
            escaped -> {
                current.append(c)
                escaped = false
            }
            c == '\\' -> escaped = true
            c == '|' -> {
                cells.add(current.toString().trim())
                current.clear()
            }
            else -> current.append(c)
        }
    }
    if (escaped) current.append('\\')
    cells.add(current.toString().trim())
    return cells
}

internal fun List<String>.normalizeTableCells(columnCount: Int): List<String> {
    if (size == columnCount) return this
    if (size > columnCount) return take(columnCount)
    return this + List(columnCount - size) { "" }
}

internal fun stableMarkdownTableRowKey(index: Int, cells: List<String>): String {
    return "row-$index-${cells.joinToString(separator = "\u001F").hashCode()}"
}

fun parseMarkdownTable(text: String): ParsedMarkdownTable? {
    val lines = text
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    if (lines.size < 2) return null
    if (!lines[0].contains('|')) return null
    if (!lineLooksLikeTableSeparator(lines[1], 0, lines[1].length)) return null

    val header = splitMarkdownTableRow(lines[0])
    val separator = splitMarkdownTableRow(lines[1])
    if (header.isEmpty() || separator.isEmpty()) return null

    val columnCount = maxOf(header.size, separator.size)
    val normalizedHeader = header.normalizeTableCells(columnCount)
    val alignments = separator
        .normalizeTableCells(columnCount)
        .map { it.toParsedTableColumnAlignment() }
    val rows = lines
        .drop(2)
        .filterNot { lineLooksLikeTableSeparator(it, 0, it.length) }
        .mapIndexed { index, line ->
            if (!line.contains('|')) return null
            val cells = splitMarkdownTableRow(line).normalizeTableCells(columnCount)
            ParsedTableRow(
                key = stableMarkdownTableRowKey(index, cells),
                cells = cells,
            )
        }
    val tableRows = listOf(normalizedHeader) + rows.map { it.cells }
    return ParsedMarkdownTable(
        header = normalizedHeader,
        rows = rows,
        alignments = alignments,
        columnWidths = markdownTableColumnWidths(tableRows, columnCount),
    )
}

private fun String.toParsedTableColumnAlignment(): ParsedTableColumnAlignment {
    val trimmed = trim()
    return when {
        trimmed.startsWith(':') && trimmed.endsWith(':') -> ParsedTableColumnAlignment.Center
        trimmed.endsWith(':') -> ParsedTableColumnAlignment.End
        else -> ParsedTableColumnAlignment.Start
    }
}

internal fun markdownTableColumnWidths(
    rows: List<List<String>>,
    columnCount: Int,
): List<Int> {
    if (columnCount <= 0) return emptyList()
    val scores = MutableList(columnCount) { MIN_TABLE_COLUMN_WIDTH_DP }
    rows.forEach { row ->
        row.take(columnCount).forEachIndexed { index, cell ->
            scores[index] = maxOf(scores[index], cell.markdownTableCellWidthScore())
        }
    }
    return scores.map { it.coerceIn(MIN_TABLE_COLUMN_WIDTH_DP, MAX_TABLE_COLUMN_WIDTH_DP) }
}

private fun String.markdownTableCellWidthScore(): Int {
    val plain = stripTableCellMarkdown()
    val longestWord = plain
        .split(Regex("\\s+"))
        .maxOfOrNull { it.length }
        ?: 0
    val lineLength = plain.length.coerceAtMost(56)
    return BASE_TABLE_CELL_WIDTH_DP +
        (longestWord * TABLE_CELL_WORD_WIDTH_STEP_DP) +
        (lineLength * TABLE_CELL_LINE_WIDTH_STEP_DP)
}

private fun String.stripTableCellMarkdown(): String =
    replace(markdownLinkSourceRegex) { match -> match.groupValues[1] }
        .replace(markdownCodeSourceRegex) { match -> match.groupValues[1] }
        .replace(markdownMarkerSourceRegex, "")
        .trim()

private const val MIN_TABLE_COLUMN_WIDTH_DP = 96
private const val MAX_TABLE_COLUMN_WIDTH_DP = 360
private const val BASE_TABLE_CELL_WIDTH_DP = 64
private const val TABLE_CELL_WORD_WIDTH_STEP_DP = 5
private const val TABLE_CELL_LINE_WIDTH_STEP_DP = 2

private val markdownLinkSourceRegex = Regex("""\[([^]]+)]\([^)]+\)""")
private val markdownCodeSourceRegex = Regex("""`([^`\n]+)`""")
private val markdownMarkerSourceRegex = Regex("""\*\*|__|\*|_|~~""")

internal fun buildStreamingMarkdownRenderPlan(
    partition: StreamingMarkdownPartition,
    isStreaming: Boolean,
): StreamingMarkdownRenderPlan {
    // Keep the renderer contract simple: completed markdown, including table rows that crossed
    // findLastSafeBoundary(), remains in keyed committed blocks; the still-mutating tail always
    // renders as plain Text. In particular, do not stitch a committed table block together with
    // the in-flight row and send it back through MarkdownText at paint cadence — that recreates the
    // table subtree on every partial-row tick and is the source of table flicker.
    if (!isStreaming) {
        val lastIndex = partition.committedBlocks.lastIndex
        val last = partition.committedBlocks.getOrNull(lastIndex)
        if (last?.text?.looksLikeMarkdownTable() == true && partition.activeTail.looksLikeTableRowTail()) {
            val combinedText = last.text + partition.activeTail.ensureTrailingNewline()
            return StreamingMarkdownRenderPlan(
                committedBlocks = partition.committedBlocks.dropLast(1) +
                    MarkdownBlock(
                        key = "blk-$lastIndex-${combinedText.hashCode()}",
                        text = combinedText,
                    ),
                activeTail = "",
            )
        }
    }

    return StreamingMarkdownRenderPlan(
        committedBlocks = partition.committedBlocks,
        activeTail = partition.activeTail,
    )
}

fun partitionStreamingMarkdown(text: String): StreamingMarkdownPartition {
    if (text.isEmpty()) {
        return StreamingMarkdownPartition(committedBlocks = emptyList(), activeTail = "")
    }

    val boundary = findLastSafeBoundary(text)
    val prefix = text.substring(0, boundary)
    val activeTail = text.substring(boundary)
    return StreamingMarkdownPartition(
        committedBlocks = splitMarkdownBlocks(prefix),
        activeTail = activeTail,
    )
}

/**
 * Walks [text] once to find the index of the last position that is "safe"
 * to use as a markdown render boundary. A safe boundary satisfies all of:
 *
 * 1. The position is immediately after either:
 *    a. A paragraph break (`\n\n`), or
 *    b. A completed table row, or the header and separator when the next line begins.
 * 2. The number of unescaped triple-backtick fences in `text[0..pos]`
 *    is even (no unclosed code fence — an unclosed fence would absorb
 *    subsequent content into a code block on the next chunk).
 * 3. The number of `$$` markers in `text[0..pos]` is even (no unclosed
 *    display-math fence — same reasoning).
 *
 * Returns the index of the boundary, or `0` if no safe boundary exists
 * yet (e.g. the entire stream so far is one paragraph, or contains an
 * unclosed fence with no subsequent paragraph break).
 *
 * Inline emphasis closure (`**bold**`, `*ital*`, `` `code` ``) is NOT
 * tracked — those are inline constructs that mikepenz re-parses cheaply
 * and don't catastrophically break subsequent paragraph rendering. Only
 * BLOCK-level fences (code fence, display math) need parity tracking
 * because they greedily absorb following content.
 *
 * Single-pass O(N) with one table tracker and separator checks.
 */
internal fun findLastSafeBoundary(text: String): Int {
    if (text.length < 2) return 0
    val table = PipeRun(text)
    var lastSafe = 0
    var start = 0
    text.scanFences { end, open ->
        if (!open) {
            lastSafe = table.boundaryAfterLine(start, end) ?: lastSafe
        }
        start = end + 1
    }
    // A partial first row (or prose) promotes the header and separator. Whitespace alone must not.
    if (table.hasSeparator && (start until text.length).any { text[it] !in " \t\n" }) return start
    return lastSafe
}

// Fence parity is independent, even for markers mid-line. The committed splitter, in contrast,
// opens atomic blocks only at line starts. A newline inside a fence still advances line offsets.
private inline fun String.scanFences(onNewline: (Int, Boolean) -> Unit): Boolean {
    var code = false
    var math = false
    var index = 0
    while (index < length) {
        when {
            startsWith("```", index) -> {
                code = !code
                index += 3
            }
            isDisplayMathFenceAt(this, index) -> {
                math = !math
                index += 2
            }
            else -> {
                if (this[index] == '\n') onNewline(index, code || math)
                index++
            }
        }
    }
    return code || math
}

/** Only the second consecutive pipe-bearing line can establish a table. */
private class PipeRun(private val source: String) {
    var headerStart = 0
        private set
    private var lines = 0
    var hasSeparator = false
        private set
    val hasRows get() = hasSeparator && lines >= 3

    fun reset() {
        lines = 0
        hasSeparator = false
    }

    fun append(start: Int, end: Int) {
        if (lines == 0) headerStart = start
        lines++
        if (lines == 2) hasSeparator = lineLooksLikeTableSeparator(source, start, end)
    }

    fun boundaryAfterLine(start: Int, end: Int): Int? {
        if (lineHasPipe(source, start, end)) {
            append(start, end)
            // Commit each completed data row, but never just a separator at the end of input.
            return if (hasRows) end + 1 else null
        }
        val boundary = when {
            start == end -> end + 1
            hasSeparator -> start
            else -> null
        }
        reset()
        return boundary
    }
}

/**
 * Split a committed markdown [prefix] into independently-keyed blocks
 * for incremental rendering. The boundary detector ([findLastSafeBoundary])
 * already guarantees [prefix] ends at a "safe" point (no open code/math
 * fence, no in-flight table row), so we can scan forward from the start
 * and emit one block per:
 *
 *   - **Paragraph** — a run of text terminated by `\n\n` (the standard
 *     CommonMark paragraph break).
 *   - **Closed code fence** — `` ``` ... ``` ``, treated as a single
 *     block even if it contains internal blank lines (otherwise we'd
 *     shred fenced code and lose syntax highlighting context).
 *   - **Closed display-math fence** — `$$ ... $$`, same reasoning.
 *   - **Complete GFM table** — header + separator + ≥1 data row,
 *     terminated by either `\n\n` or a non-pipe line. Splitting
 *     mid-table would render rows as separate one-row tables, which
 *     mikepenz cannot stitch back together.
 *
 * Block keys encode `(index, contentHash)` — the index makes ordering
 * explicit (so swapping two structurally-similar paragraphs invalidates
 * both keys, not neither), and the hash defends against the rare case
 * where a snapshot-shaped re-emission silently mutates an
 * already-committed block (we want the renderer to invalidate, not
 * silently reuse the stale tree).
 *
 * Performance: O(N) over [prefix] length. Called
 * inside `remember(prefix)` so it runs once per prefix-advance, not
 * per-recompose.
 *
 * Returns an empty list for an empty prefix.
 */
internal fun splitMarkdownBlocks(prefix: String): List<MarkdownBlock> =
    if (prefix.isEmpty()) emptyList() else CommittedBlocks(prefix).split()

private class CommittedBlocks(private val source: String) {
    private val blocks = mutableListOf<MarkdownBlock>()
    private val table = PipeRun(source)
    private var blockStart = 0

    fun split(): List<MarkdownBlock> {
        var start = 0
        while (start < source.length) {
            start = when {
                source.startsWith("```", start) -> emitFence(start, codeEnd(start + 3))
                isDisplayMathFenceAt(source, start) -> emitFence(start, mathEnd(start + 2))
                source[start] == '\n' -> emitThroughPadding(start)
                else -> consumeLine(start)
            }
        }
        emit(source.length)
        return blocks
    }

    private fun consumeLine(start: Int): Int {
        val newline = source.indexOf('\n', start)
        val end = if (newline < 0) source.length else newline
        if (!lineHasPipe(source, start, end)) {
            if (table.hasRows) emit(start)
            table.reset()
        } else if (newline >= 0) {
            table.append(start, end)
            // Split off prose above the header without losing the in-progress table.
            if (table.hasSeparator) emit(table.headerStart)
        }
        return end + 1
    }

    private fun codeEnd(start: Int): Int {
        var index = start
        while (index + 2 <= source.length) {
            if (source.startsWith("```", index)) return index + 3
            index++
        }
        return index
    }

    private fun mathEnd(start: Int): Int {
        var index = start
        while (index < source.length) {
            if (isDisplayMathFenceAt(source, index)) return index + 2
            index++
        }
        return index
    }

    private fun emitFence(start: Int, end: Int): Int {
        emit(start)
        return emitThroughPadding(end)
    }

    private fun emitThroughPadding(start: Int): Int {
        var end = start
        while (end < source.length && source[end] == '\n') end++
        emit(end)
        table.reset()
        return end
    }

    private fun emit(end: Int) {
        if (end <= blockStart) return
        val raw = source.substring(blockStart, end)
        blocks.add(MarkdownBlock("blk-${blocks.size}-${raw.hashCode()}", raw))
        blockStart = end
    }
}

/**
 * Returns true if [tail] contains an UNCLOSED
 * triple-backtick or `$$` block fence.
 *
 * The streaming tail (everything past the last safe paragraph boundary)
 * is normally rendered through [MarkdownText] so emphasis, lists, and
 * inline code format live during the stream. But if the tail begins or
 * contains a `\`\`\`` or `$$` with no matching close yet, mikepenz will
 * interpret the open fence as starting a giant code/math block that
 * absorbs the rest of the bubble — producing a visual artifact much
 * worse than the inline-emphasis flicker we accept elsewhere.
 *
 * Counts unescaped triple-backticks and `$$` markers; returns true iff
 * either count is odd (i.e. an unclosed fence is open). O(N) over the
 * tail, no allocations.
 *
 * Single backtick (inline code) and single `$` (inline math) are NOT
 * tracked here — those are inline constructs that mikepenz tolerates
 * being unclosed, and they don't catastrophically absorb subsequent
 * content. A single `$` is math only by Pandoc's rule
 * ([PandocDollarMathParser]), so currency never opens anything.
 */
fun tailHasOpenBlockFence(tail: String): Boolean = tail.scanFences { _, _ -> }

/**
 * True when [text] has an unescaped `$$` display-math fence at [index]. Only `$$` opens block math;
 * a single `$` is inline at most (Pandoc's rule, [PandocDollarMathParser]) and `\$$` is a literal
 * dollar followed by a single one.
 */
internal fun isDisplayMathFenceAt(text: String, index: Int): Boolean {
    if (!text.startsWith("$$", index)) return false
    var slashes = 0
    var i = index - 1
    while (i >= 0 && text[i] == '\\') {
        slashes++
        i--
    }
    return slashes % 2 == 0
}
