package ca.oculair.baken.ui.chat.render

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import ca.oculair.baken.data.tooloutput.DiffFile
import ca.oculair.baken.data.tooloutput.ToolOutputBlock
import ca.oculair.baken.data.tooloutput.ToolOutputDocument
import ca.oculair.baken.data.tooloutput.ToolOutputParser
import ca.oculair.baken.ui.theme.customColors
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

private const val TOOL_OUTPUT_DOCUMENT_CACHE_ENTRIES = 32
private const val TOOL_OUTPUT_HIGHLIGHT_CACHE_ENTRIES = 128
private const val TOOL_OUTPUT_CACHE_FINGERPRINT_CHARS = 96

private val toolOutputDocumentCache =
    ToolOutputLruCache<ToolOutputContentKey, ToolOutputDocument>(
        TOOL_OUTPUT_DOCUMENT_CACHE_ENTRIES,
    )
private val toolOutputHighlightCache =
    ToolOutputLruCache<ToolOutputHighlightCacheKey, List<ToolOutputHighlightSpan>>(
        TOOL_OUTPUT_HIGHLIGHT_CACHE_ENTRIES,
    )

private object ToolOutputCaches {
    fun getDocument(key: ToolOutputContentKey): ToolOutputDocument? =
        toolOutputDocumentCache.get(key)

    fun getHighlightSpans(key: ToolOutputHighlightCacheKey): List<ToolOutputHighlightSpan>? =
        toolOutputHighlightCache.get(key)
}

private data class ToolOutputHighlightCacheKey(
    val content: ToolOutputContentKey,
    val mode: ToolOutputHighlightMode,
    val languageHint: String?,
)

internal enum class ToolOutputHighlightMode {
    None,
    Json,
    Code,
    Shell,
    Log,
    Table,
}

internal enum class ToolOutputHighlightKind {
    Key,
    StringLiteral,
    Number,
    Literal,
    Keyword,
    Function,
    Comment,
    Punctuation,
    Prompt,
    Success,
    Warning,
    Error,
    Header,
}

internal data class ToolOutputHighlightSpan(
    val start: Int,
    val end: Int,
    val kind: ToolOutputHighlightKind,
)

private data class ToolOutputContentKey(
    val length: Int,
    val hash: Int,
    val prefix: String,
    val suffix: String,
)

private fun String.toolOutputContentKey(): ToolOutputContentKey =
    ToolOutputContentKey(
        length = length,
        hash = hashCode(),
        prefix = take(TOOL_OUTPUT_CACHE_FINGERPRINT_CHARS),
        suffix = takeLast(TOOL_OUTPUT_CACHE_FINGERPRINT_CHARS),
    )

private fun cachedToolOutputDocument(raw: String): ToolOutputDocument {
    if (raw.length > ToolOutputDocumentMaxCacheableRawChars) {
        return ToolOutputParser.parse(raw)
    }
    return toolOutputDocumentCache.getOrPut(raw.toolOutputContentKey()) {
        ToolOutputParser.parse(raw)
    }
}

internal fun cachedToolOutputHighlightSpans(
    text: String,
    mode: ToolOutputHighlightMode,
    languageHint: String? = null,
): List<ToolOutputHighlightSpan> =
    toolOutputHighlightCache.getOrPut(
        ToolOutputHighlightCacheKey(
            content = text.toolOutputContentKey(),
            mode = mode,
            languageHint = languageHint,
        )
    ) {
        highlightToolOutputText(text = text, mode = mode, languageHint = languageHint)
    }

private fun clearToolOutputRenderCachesForTest() {
    toolOutputDocumentCache.clear()
    toolOutputHighlightCache.clear()
}

private class ToolOutputLruCache<K, V>(
    private val maxEntries: Int,
) {
    private val lock = SynchronizedObject()
    private val values = linkedMapOf<K, V>()

    fun get(key: K): V? = synchronized(lock) {
        val value = values.remove(key) ?: return null
        values[key] = value
        value
    }

    fun getOrPut(key: K, producer: () -> V): V {
        get(key)?.let { return it }
        val produced = producer()
        return synchronized(lock) {
            values[key]?.let { return it }
            values[key] = produced
            while (values.size > maxEntries) {
                values.remove(values.keys.first())
            }
            produced
        }
    }

    fun clear() {
        synchronized(lock) {
            values.clear()
        }
    }
}

internal data class ToolOutputSyntaxColors(
    val default: Color,
    val key: Color,
    val stringLiteral: Color,
    val number: Color,
    val literal: Color,
    val keyword: Color,
    val function: Color,
    val comment: Color,
    val punctuation: Color,
    val prompt: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val header: Color,
)

@Composable
internal fun toolOutputSyntaxColors(isError: Boolean): ToolOutputSyntaxColors {
    val customColors = MaterialTheme.customColors
    val scheme = MaterialTheme.colorScheme
    return ToolOutputSyntaxColors(
        default = if (isError) scheme.error else scheme.onSurfaceVariant,
        key = scheme.primary,
        stringLiteral = scheme.tertiary,
        number = scheme.secondary,
        literal = scheme.primary.copy(alpha = 0.88f),
        keyword = scheme.primary,
        function = scheme.secondary,
        comment = scheme.onSurfaceVariant.copy(alpha = 0.6f),
        punctuation = scheme.onSurfaceVariant.copy(alpha = 0.62f),
        prompt = scheme.primary,
        success = customColors.successColor,
        warning = customColors.warningTextColor,
        error = scheme.error,
        header = scheme.primary.copy(alpha = 0.88f),
    )
}

internal fun highlightToolOutputText(
    text: String,
    mode: ToolOutputHighlightMode,
    languageHint: String? = null,
): List<ToolOutputHighlightSpan> = when (mode) {
    ToolOutputHighlightMode.None -> emptyList()
    ToolOutputHighlightMode.Json -> highlightJsonOutput(text)
    ToolOutputHighlightMode.Code -> CodeHighlights(text).collect(languageHint)
    ToolOutputHighlightMode.Shell -> highlightShellOutput(text)
    ToolOutputHighlightMode.Log -> highlightLogOutput(text)
    ToolOutputHighlightMode.Table -> highlightTableOutput(text)
}

internal fun highlightJsonOutput(text: String): List<ToolOutputHighlightSpan> {
    val spans = mutableListOf<ToolOutputHighlightSpan>()
    var index = 0
    while (index < text.length && spans.hasHighlightBudget()) {
        when {
            text[index] == '"' -> {
                val end = scanQuotedString(text, index)
                val kind = if (isJsonObjectKey(text, end)) {
                    ToolOutputHighlightKind.Key
                } else {
                    ToolOutputHighlightKind.StringLiteral
                }
                spans.addValid(index, end, kind)
                index = end
            }
            text[index].isNumberStart(text, index) -> {
                val end = scanNumber(text, index)
                spans.addValid(index, end, ToolOutputHighlightKind.Number)
                index = end
            }
            text.startsWithJsonLiteral(index) != null -> {
                val literal = text.startsWithJsonLiteral(index).orEmpty()
                spans.addValid(index, index + literal.length, ToolOutputHighlightKind.Literal)
                index += literal.length
            }
            text[index] in "{}[]:," -> {
                spans.addValid(index, index + 1, ToolOutputHighlightKind.Punctuation)
                index++
            }
            else -> index++
        }
    }
    return spans
}

private class CodeHighlights(private val text: String) {
    private val spans = mutableListOf<ToolOutputHighlightSpan>()
    private val occupied = BooleanArray(text.length)

    // Each pass reserves its matches against all later passes. Keep the order even at the span limit.
    fun collect(languageHint: String?): List<ToolOutputHighlightSpan> {
        reserveCommentsAndStrings(languageHint.allowsHashComments())
        reserveMatches(keywordRegex(languageHint), ToolOutputHighlightKind.Keyword)
        reserveMatches(codeNumberRegex, ToolOutputHighlightKind.Number)
        reserveMatches(codeFunctionRegex, ToolOutputHighlightKind.Function)
        addPunctuation()
        return spans
    }

    private fun reserveCommentsAndStrings(hashComments: Boolean) {
        var index = 0
        while (index < text.length && spans.hasHighlightBudget()) {
            index = when {
                text.startsWith("/*", index) -> {
                    val end = text.indexOf("*/", index + 2).takeIf { it >= 0 }?.plus(2) ?: text.length
                    reserve(index, end, ToolOutputHighlightKind.Comment)
                }
                text.startsWith("//", index) || (hashComments && text[index] == '#') ->
                    reserve(index, text.lineEnd(index), ToolOutputHighlightKind.Comment)
                text[index] in "\"'`" -> reserve(index, scanQuotedString(text, index), ToolOutputHighlightKind.StringLiteral)
                else -> index + 1
            }
        }
    }

    private fun reserveMatches(regex: Regex, kind: ToolOutputHighlightKind) {
        for (match in regex.findAll(text)) {
            if (!spans.hasHighlightBudget()) return
            val range = match.range
            if (range.none { occupied[it] }) reserve(range.first, range.last + 1, kind)
        }
    }

    private fun reserve(start: Int, end: Int, kind: ToolOutputHighlightKind): Int {
        if (spans.addValid(start, end, kind)) occupied.fill(true, start, end)
        return end
    }

    private fun addPunctuation() {
        for (index in text.indices) {
            if (!spans.hasHighlightBudget()) return
            if (!occupied[index] && text[index] in codePunctuation) {
                spans.addValid(index, index + 1, ToolOutputHighlightKind.Punctuation)
            }
        }
    }
}

private fun String.lineEnd(start: Int) = indexOf('\n', start).takeIf { it >= 0 } ?: length

private fun highlightShellOutput(text: String): List<ToolOutputHighlightSpan> {
    val spans = highlightLogOutput(text)
    var lineStart = 0
    for (line in text.splitToSequence('\n')) {
        if (!spans.hasHighlightBudget()) break
        spans.addShellLine(line, lineStart)
        lineStart += line.length + 1
    }
    return spans
}

private fun MutableList<ToolOutputHighlightSpan>.addShellLine(line: String, offset: Int) {
    val prompt = when {
        line.startsWith("$ ") || line.startsWith("> ") -> 2
        line.startsWith("PS> ") -> 4
        else -> return
    }
    addValid(offset, offset + prompt, ToolOutputHighlightKind.Prompt)
    var commandEnd = prompt
    while (commandEnd < line.length && !line[commandEnd].isWhitespace()) commandEnd++
    addValid(offset + prompt, offset + commandEnd, ToolOutputHighlightKind.Keyword)
    for (match in shellFlagRegex.findAll(line, commandEnd)) {
        if (!hasHighlightBudget()) break
        addValid(offset + match.range.first, offset + match.range.last + 1, ToolOutputHighlightKind.Literal)
    }
}

private fun highlightLogOutput(text: String) = mutableListOf<ToolOutputHighlightSpan>().apply {
    addMatches(text, errorWordRegex, ToolOutputHighlightKind.Error)
    addMatches(text, warningWordRegex, ToolOutputHighlightKind.Warning)
    addMatches(text, successWordRegex, ToolOutputHighlightKind.Success)
    addMatches(text, codeNumberRegex, ToolOutputHighlightKind.Number)
}

private fun highlightTableOutput(text: String) = mutableListOf<ToolOutputHighlightSpan>().apply {
    addValid(0, text.lineEnd(0), ToolOutputHighlightKind.Header)
    addMatches(text, codeNumberRegex, ToolOutputHighlightKind.Number)
}

private fun MutableList<ToolOutputHighlightSpan>.addMatches(text: String, regex: Regex, kind: ToolOutputHighlightKind) {
    for (match in regex.findAll(text)) {
        if (!hasHighlightBudget()) break
        addValid(match.range.first, match.range.last + 1, kind)
    }
}

internal fun MutableList<ToolOutputHighlightSpan>.addValid(
    start: Int,
    end: Int,
    kind: ToolOutputHighlightKind,
): Boolean {
    if (start !in 0 until end) return false
    if (!hasHighlightBudget()) return false
    add(ToolOutputHighlightSpan(start = start, end = end, kind = kind))
    return true
}

internal fun List<ToolOutputHighlightSpan>.hasHighlightBudget(): Boolean =
    size < ToolOutputMaxHighlightSpans

internal fun scanQuotedString(text: String, start: Int): Int {
    val quote = text[start]
    var index = start + 1
    var escaped = false
    while (index < text.length) {
        val char = text[index]
        when {
            escaped -> escaped = false
            char == '\\' -> escaped = true
            char == quote -> return index + 1
        }
        index++
    }
    return text.length
}

internal fun isJsonObjectKey(text: String, stringEnd: Int): Boolean {
    var index = stringEnd
    while (index < text.length && text[index].isWhitespace()) {
        index++
    }
    return index < text.length && text[index] == ':'
}

internal fun Char.isNumberStart(text: String, index: Int): Boolean =
    isDigit() || (this == '-' && text.charOrNull(index + 1)?.isDigit() == true)

private fun scanNumber(text: String, start: Int): Int {
    val firstDigit = if (text.charOrNull(start) == '-') start + 1 else start
    var end = text.skipDigits(firstDigit)
    if (text.charOrNull(end) == '.') end = text.skipDigits(end + 1)
    if (text.charOrNull(end)?.lowercaseChar() != 'e') return end
    val exponent = when (text.charOrNull(end + 1)) {
        '+', '-' -> end + 2
        else -> end + 1
    }
    return text.skipDigits(exponent)
}

private fun String.skipDigits(start: Int): Int {
    var end = start
    while (charOrNull(end)?.isDigit() == true) end++
    return end
}

internal fun String.startsWithJsonLiteral(index: Int): String? =
    jsonLiterals.firstOrNull { literal ->
        startsWith(literal, startIndex = index) &&
            charOrNull(index + literal.length)?.let { it.isLetterOrDigit() || it == '_' } != true
    }

internal fun String.charOrNull(index: Int): Char? =
    if (index in indices) this[index] else null

internal fun String?.allowsHashComments(): Boolean =
    this == "bash" || this == "python" || this == "shell" || this == "sh"

// perf/frame-budget-audit: the keyword alternation regex was recompiled on
// every keywordRegex(...) call (each builds a big `\b(a|b|c|...)\b` pattern via
// joinToString + Regex.escape). The keyword sets are static, so compile each of
// the five language variants exactly once and reuse them. This sits on the
// tool-output code-highlight path; highlight results are cached downstream but
// the compile itself was pure waste on every cache miss.
private fun compileKeywordRegex(keywords: Set<String>): Regex =
    Regex("""\b(${keywords.joinToString("|") { Regex.escape(it) }})\b""")

private val kotlinKeywordRegex by lazy { compileKeywordRegex(kotlinKeywords) }
private val pythonKeywordRegex by lazy { compileKeywordRegex(pythonKeywords) }
private val javascriptKeywordRegex by lazy { compileKeywordRegex(javascriptKeywords) }
private val shellKeywordRegex by lazy { compileKeywordRegex(shellKeywords) }
private val commonKeywordRegex by lazy { compileKeywordRegex(commonCodeKeywords) }

internal fun keywordRegex(languageHint: String?): Regex = when (languageHint) {
    "kotlin" -> kotlinKeywordRegex
    "python" -> pythonKeywordRegex
    "javascript" -> javascriptKeywordRegex
    "bash", "sh", "shell" -> shellKeywordRegex
    else -> commonKeywordRegex
}

private val jsonLiterals = listOf("true", "false", "null")
private val codePunctuation = setOf('{', '}', '[', ']', '(', ')', '.', ',', ':', ';', '=', '+', '-', '*', '/', '<', '>')
private val codeNumberRegex = Regex("""\b\d+(?:\.\d+)?\b""")
private val codeFunctionRegex = Regex("""\b[A-Za-z_][A-Za-z0-9_]*(?=\s*\()""")
private val shellFlagRegex = Regex("""(?<=\s)-{1,2}[A-Za-z0-9][A-Za-z0-9_-]*""")
private val errorWordRegex = Regex("""\b(ERROR|ERR|FAILED|FAILURE|FAIL|FATAL|EXCEPTION|DENIED|CRASHED)\b""", RegexOption.IGNORE_CASE)
private val warningWordRegex = Regex("""\b(WARN|WARNING|CAUTION|SKIPPED)\b""", RegexOption.IGNORE_CASE)
private val successWordRegex = Regex("""\b(OK|SUCCESS|PASSED|DONE|CLEAN|COMPLETE|COMPLETED)\b""", RegexOption.IGNORE_CASE)
private val commonCodeKeywords = setOf(
    "as",
    "async",
    "await",
    "break",
    "catch",
    "class",
    "const",
    "continue",
    "def",
    "else",
    "false",
    "for",
    "fun",
    "function",
    "if",
    "import",
    "in",
    "let",
    "new",
    "null",
    "object",
    "package",
    "return",
    "throw",
    "true",
    "try",
    "val",
    "var",
    "when",
    "while",
)
private val kotlinKeywords = commonCodeKeywords + setOf(
    "data",
    "internal",
    "is",
    "override",
    "private",
    "sealed",
    "suspend",
)
private val pythonKeywords = commonCodeKeywords + setOf(
    "elif",
    "except",
    "finally",
    "from",
    "None",
    "pass",
    "raise",
    "with",
    "yield",
)
private val javascriptKeywords = commonCodeKeywords + setOf(
    "export",
    "extends",
    "interface",
    "this",
    "type",
)
private val shellKeywords = setOf(
    "cd",
    "cat",
    "cp",
    "echo",
    "find",
    "git",
    "grep",
    "ls",
    "mkdir",
    "mv",
    "npm",
    "pnpm",
    "rm",
    "rg",
    "sed",
    "yarn",
)

private data class LimitedText(
    val text: String,
    val omittedLines: Int,
    val omittedChars: Int,
)

private data class LimitedDiffFiles(
    val files: List<DiffFile>,
    val omittedLines: Int,
)

private fun limitDiffFilesForRendering(
    files: List<DiffFile>,
    maxLines: Int = ToolOutputMaxRenderedLines,
): LimitedDiffFiles {
    if (maxLines <= 0) {
        return LimitedDiffFiles(files = emptyList(), omittedLines = files.sumOf { it.lines.size })
    }

    val limitedFiles = mutableListOf<DiffFile>()
    var usedLines = 0
    var omittedLines = 0
    files.forEach { file ->
        val remaining = maxLines - usedLines
        if (remaining <= 0) {
            omittedLines += file.lines.size
        } else {
            val visibleLines = file.lines.take(remaining)
            if (visibleLines.isNotEmpty()) {
                limitedFiles += file.copy(lines = visibleLines)
            }
            usedLines += visibleLines.size
            omittedLines += file.lines.size - visibleLines.size
        }
    }
    return LimitedDiffFiles(files = limitedFiles, omittedLines = omittedLines)
}

private fun limitRenderedText(
    text: String,
    maxLines: Int = ToolOutputMaxRenderedLines,
    maxChars: Int = ToolOutputMaxRenderedChars,
): LimitedText {
    val lines = text.lines()
    val safeMaxLines = maxLines.coerceAtLeast(0)
    val safeMaxChars = maxChars.coerceAtLeast(0)
    val omittedLines = (lines.size - safeMaxLines).coerceAtLeast(0)
    val byLine = lines.take(safeMaxLines).joinToString("\n")
    val rendered = byLine.take(safeMaxChars)
    val omittedChars = (byLine.length - rendered.length).coerceAtLeast(0)
    return LimitedText(text = rendered, omittedLines = omittedLines, omittedChars = omittedChars)
}

private fun formatTable(rows: List<List<String>>): String {
    if (rows.isEmpty()) return ""
    val width = rows.maxOf { it.size }
    val columnWidths = (0 until width).map { column ->
        rows.maxOf { row -> row.getOrNull(column)?.length ?: 0 }
    }
    return rows.joinToString("\n") { row ->
        (0 until width).joinToString("  ") { column ->
            row.getOrNull(column).orEmpty().padEnd(columnWidths[column])
        }.trimEnd()
    }
}

private fun ToolOutputBlock.previewText(): String = when (this) {
    is ToolOutputBlock.Json -> pretty
    is ToolOutputBlock.Diff -> raw
    is ToolOutputBlock.StackTrace -> headline
    is ToolOutputBlock.ShellTranscript -> output.ifBlank { commandLines.joinToString("\n") }
    is ToolOutputBlock.AnsiLog -> stripped
    is ToolOutputBlock.Table -> formatTable(rows)
    is ToolOutputBlock.CodeLike -> raw
    is ToolOutputBlock.PlainText -> raw
}

private fun ToolOutputBlock.highlightMode(): ToolOutputHighlightMode = when (this) {
    is ToolOutputBlock.Json -> ToolOutputHighlightMode.Json
    is ToolOutputBlock.Diff -> ToolOutputHighlightMode.None
    is ToolOutputBlock.StackTrace -> ToolOutputHighlightMode.Log
    is ToolOutputBlock.ShellTranscript -> ToolOutputHighlightMode.Shell
    is ToolOutputBlock.AnsiLog -> ToolOutputHighlightMode.Log
    is ToolOutputBlock.Table -> ToolOutputHighlightMode.Table
    is ToolOutputBlock.CodeLike -> ToolOutputHighlightMode.Code
    is ToolOutputBlock.PlainText -> ToolOutputHighlightMode.Log
}
