package ca.oculair.baken.ui.markdown

import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.flavours.gfm.StrikeThroughDelimiterParser
import org.intellij.markdown.parser.sequentialparsers.EmphasisLikeParser
import org.intellij.markdown.parser.sequentialparsers.RangesListBuilder
import org.intellij.markdown.parser.sequentialparsers.SequentialParser
import org.intellij.markdown.parser.sequentialparsers.SequentialParserManager
import org.intellij.markdown.parser.sequentialparsers.TokensCache
import org.intellij.markdown.parser.sequentialparsers.impl.AutolinkParser
import org.intellij.markdown.parser.sequentialparsers.impl.BacktickParser
import org.intellij.markdown.parser.sequentialparsers.impl.EmphStrongDelimiterParser
import org.intellij.markdown.parser.sequentialparsers.impl.ImageParser
import org.intellij.markdown.parser.sequentialparsers.impl.InlineLinkParser
import org.intellij.markdown.parser.sequentialparsers.impl.ReferenceLinkParser

/**
 * GitHub-flavoured markdown as chat renders it: GFM, except that a single `$` pairs into inline
 * math only by Pandoc's rule ([PandocDollarMathParser]). Stock GFM pairs any two dollars on a line,
 * so a reply quoting prices (`$16/TB and **72 TB for about $2,040**`) lost both dollars and the
 * emphasis between them. Every chat markdown pass (the shared renderer, the Android rich renderer and
 * the reference-definition scan) parses with this flavour, so all platforms agree on what is math.
 */
class ChatMarkdownFlavourDescriptor : GFMFlavourDescriptor() {
    override val sequentialParserManager: SequentialParserManager = object : SequentialParserManager() {
        // GFM's own inline sequence, with the math parser replaced.
        override fun getParserSequence(): List<SequentialParser> = listOf(
            AutolinkParser(listOf(MarkdownTokenTypes.AUTOLINK, GFMTokenTypes.GFM_AUTOLINK)),
            BacktickParser(),
            PandocDollarMathParser(),
            ImageParser(),
            InlineLinkParser(),
            ReferenceLinkParser(),
            EmphasisLikeParser(EmphStrongDelimiterParser(), StrikeThroughDelimiterParser()),
        )
    }
}

/**
 * Dollar math by Pandoc's rule. `$$…$$` is always math. A single `$…$` is math only when the opening
 * `$` is followed by a non-space, and the next single `$` on the same line closes it: preceded by a
 * non-space and not followed by a digit. A `$` that cannot close leaves its opener literal, so
 * `$1,560 vs $2,040` and `$16/TB and $2,040` stay text, and their emphasis still parses.
 */
internal class PandocDollarMathParser : SequentialParser {
    override fun parse(tokens: TokensCache, rangesToGlue: List<IntRange>): SequentialParser.ParsingResult {
        val result = SequentialParser.ParsingResultBuilder()
        val delegate = RangesListBuilder()
        var iterator: TokensCache.Iterator = tokens.RangesListIterator(rangesToGlue)
        while (iterator.type != null) {
            val close = if (iterator.type == GFMTokenTypes.DOLLAR) mathCloser(tokens, iterator) else null
            if (close == null) {
                delegate.put(iterator.index)
                iterator = iterator.advance()
                continue
            }
            val type = if (iterator.length == 1) GFMElementTypes.INLINE_MATH else GFMElementTypes.BLOCK_MATH
            result.withNode(SequentialParser.Node(IntRange(iterator.index, close.index + 1), type))
            iterator = close.advance()
        }
        return result.withFurtherProcessing(delegate.get())
    }

    private fun mathCloser(tokens: TokensCache, opener: TokensCache.Iterator): TokensCache.Iterator? {
        if (opener.length > 1) return nextDollarRun(opener.advance(), opener.length)
        if (!tokens.getRawCharAt(opener.end).isMathEdge()) return null
        var candidate = opener.advance()
        while (candidate.type != null && candidate.type != MarkdownTokenTypes.EOL) {
            if (candidate.type == GFMTokenTypes.DOLLAR) return candidate.takeIf { closesInlineMath(tokens, it) }
            candidate = candidate.advance()
        }
        return null
    }

    private fun closesInlineMath(tokens: TokensCache, candidate: TokensCache.Iterator): Boolean =
        candidate.length == 1 &&
            tokens.getRawCharAt(candidate.start - 1).isMathEdge() &&
            !tokens.getRawCharAt(candidate.end).isDigit()

    private fun nextDollarRun(from: TokensCache.Iterator, length: Int): TokensCache.Iterator? {
        var candidate = from
        while (candidate.type != null) {
            if (candidate.type == GFMTokenTypes.DOLLAR && candidate.length == length) return candidate
            candidate = candidate.advance()
        }
        return null
    }

    /** A character math may start or end against: present (not past the text) and not a space. */
    private fun Char.isMathEdge(): Boolean = this != NO_CHAR && !isWhitespace()

    private companion object {
        /** What [TokensCache.getRawCharAt] answers past either end of the text. */
        const val NO_CHAR = '\u0000'
    }
}

/**
 * [text] ready for a markdown pass: line endings made `\n` (a `\r` left the separator row and the
 * blank lines unrecognised), and a blank line opened before a table that directly follows a line of
 * prose. GFM lets a table interrupt a paragraph, but the parser the renderer uses does not, so
 * `Here's the math:` followed by the table on the next line rendered as one paragraph of pipes.
 * Lines inside a code fence, and headers indented as code, are left alone.
 */
fun prepareChatMarkdown(text: String): String {
    val unix = if ('\r' in text) text.replace("\r\n", "\n").replace('\r', '\n') else text
    return if ('|' in unix && '\n' in unix) separateTablesFromProse(unix) else unix
}

/** [text] (with `\n` line endings) with a blank line before every table header directly under prose. */
private fun separateTablesFromProse(text: String): String {
    val lines = text.split('\n')
    val out = StringBuilder(text.length + TABLE_SEPARATION_SLACK)
    var scan = PrepareScan(fence = fenceAfter(lines.first(), null), inTable = headsTable(lines, 0))
    out.append(lines.first())
    for (index in 1 until lines.size) {
        val heads = scan.fence == null && headsTable(lines, index)
        out.append('\n')
        if (heads && scan.followsProse(lines[index - 1])) out.append('\n')
        scan = PrepareScan(
            fence = fenceAfter(lines[index], scan.fence),
            inTable = heads || (scan.inTable && '|' in lines[index]),
        )
        out.append(lines[index])
    }
    return out.toString()
}

/**
 * Where [prepareChatMarkdown] is after a line: the open code fence (null when none), and whether
 * that line was in a table.
 */
private data class PrepareScan(val fence: String?, val inTable: Boolean) {
    /** True when [previous], the line just scanned, is prose: not blank, and not a table's. */
    fun followsProse(previous: String): Boolean = !inTable && previous.isNotBlank()
}

/** True when line [index] heads a table: a pipe row, not indented as code, over a separator row. */
private fun headsTable(lines: List<String>, index: Int): Boolean {
    val line = lines[index]
    val next = lines.getOrNull(index + 1) ?: return false
    if (line.leadingSpaces() >= CODE_INDENT) return false
    return '|' in line && lineLooksLikeTableSeparator(next, 0, next.length)
}

/**
 * The code fence open after [line], given the one open before it ([open], null when none): an
 * opening run of three or more backticks or tildes, indented less than code. Only a run of the same
 * character, at least as long, with nothing after it, closes it.
 */
private fun fenceAfter(line: String, open: String?): String? {
    val run = fenceRun(line) ?: return open
    return when {
        open == null -> run
        closesFence(line, run, open) -> null
        else -> open
    }
}

/** The run of three or more backticks or tildes that starts [line], indented less than code; else null. */
private fun fenceRun(line: String): String? {
    if (line.leadingSpaces() >= CODE_INDENT) return null
    val trimmed = line.trimStart()
    val marker = trimmed.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
    return trimmed.takeWhile { it == marker }.takeIf { it.length >= FENCE_MIN }
}

/** True when [run], starting [line], closes the [open] fence: same character, at least as long, nothing after. */
private fun closesFence(line: String, run: String, open: String): Boolean {
    if (run.first() != open.first() || run.length < open.length) return false
    return line.trimStart().drop(run.length).isBlank()
}

private fun String.leadingSpaces(): Int = takeWhile { it == ' ' }.length

private const val FENCE_MIN = 3
private const val CODE_INDENT = 4
private const val TABLE_SEPARATION_SLACK = 8
