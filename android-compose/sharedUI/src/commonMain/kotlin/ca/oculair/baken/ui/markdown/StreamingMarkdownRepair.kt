package ca.oculair.baken.ui.markdown

/**
 * Render-only repair pass for incomplete Markdown at the streaming tail.
 *
 * AI responses arrive as arbitrary text edits: a chunk may end after `**bold`,
 * `[link](`, `$$x`, or inside a fenced code block. Standard Markdown parsers
 * are document parsers, so they either leak the literal delimiters or let an
 * open block consume everything that follows. This pass keeps the source of
 * truth untouched and produces a temporary, syntactically-closed string only
 * for rendering the active block.
 */
fun repairIncompleteMarkdownForStreaming(text: String): String {
    if (text.isEmpty()) return text

    repairOpenCodeFence(text)?.let { return it }
    repairOpenDisplayMath(text)?.let { return it }
    repairOpenA2uiJsonTag(text)?.let { return it }
    repairOpenInlineCodeSpan(text)?.let { return it }
    repairOpenInlineMath(text)?.let { return it }

    val linkRepaired = repairDanglingLinkOrImage(text)
    return linkRepaired + inlineMarkdownClosersForLastLine(linkRepaired)
}

/** True when [text] still has an unclosed fenced code block (streaming tail). */
internal fun hasOpenMarkdownCodeFence(text: String): Boolean {
    var start = 0
    var open = false
    while (start < text.length) {
        if (text.hasFenceAtLineStart(start)) open = !open
        val newline = text.indexOf('\n', start)
        if (newline < 0) break
        start = newline + 1
    }
    return open
}

private fun String.hasFenceAtLineStart(start: Int): Boolean {
    // The streaming repair pass accepts up to four spaces (unlike partial inline markers).
    var index = start
    while (index - start < 4 && getOrNull(index) == ' ') index++
    return startsWith("```", index)
}

private fun repairOpenCodeFence(text: String): String? {
    if (!hasOpenMarkdownCodeFence(text)) return null
    val builder = StringBuilder(text)
    if (!text.endsWith('\n')) builder.append('\n')
    builder.append("```")
    return builder.toString()
}

private fun repairOpenDisplayMath(text: String): String? {
    if (!hasOpenDisplayMathFence(text)) return null
    return if (text.endsWith('$')) {
        "$text$"
    } else {
        "$text$$"
    }
}

private fun repairOpenA2uiJsonTag(text: String): String? {
    val openTagIndex = text.lastIndexOf("<a2ui-json", ignoreCase = true)
    if (openTagIndex < 0) return null

    val closeTagIndex = text.indexOf("</a2ui-json>", startIndex = openTagIndex, ignoreCase = true)
    if (closeTagIndex >= 0) return null

    return "$text</a2ui-json>"
}

private fun hasOpenDisplayMathFence(text: String): Boolean {
    var open = false
    var i = 0
    while (i <= text.length - 2) {
        if (text[i] == '\\') {
            i += 2
            continue
        }
        if (text.startsWith("$$", i) && !text.isInsideInlineCodeAt(i)) {
            open = !open
            i += 2
            continue
        }
        i++
    }
    return open
}

private fun repairOpenInlineCodeSpan(text: String): String? {
    val opener = findUnclosedInlineCodeMarker(text) ?: return null
    return text + opener
}

private fun findUnclosedInlineCodeMarker(text: String): String? {
    var index = 0
    while (index < text.length) {
        val start = findNextUnescaped(text, '`', index).takeIf { it >= 0 } ?: break
        val marker = "`".repeat(backtickRunLength(text, start))
        val close = findNextUnescapedBacktickRun(text, marker, start + marker.length)
        if (close < 0) {
            // One or two backticks alone may still grow into a block fence.
            val partialFence = marker.length < 3 && start + marker.length == text.length
            return if (partialFence && isAtLineStart(text, start)) null else marker
        }
        index = close + marker.length
    }
    return null
}

private fun isAtLineStart(text: String, index: Int): Boolean {
    var spaces = 0
    var idx = index - 1
    while (idx >= 0) {
        if (text[idx] == ' ') {
            spaces++
            if (spaces > 3) return false
        } else if (text[idx] == '\n') {
            return true
        } else {
            return false
        }
        idx--
    }
    return true
}

private fun findNextUnescapedBacktickRun(text: String, marker: String, startIndex: Int): Int {
    var searchFrom = startIndex
    while (searchFrom < text.length) {
        val index = text.indexOf(marker, startIndex = searchFrom)
        if (index < 0) return -1
        if (!text.isEscapedAt(index)) return index
        searchFrom = index + marker.length
    }
    return -1
}

/**
 * Closes a streaming line's inline `$...` math only when it is plainly math. A `$` pairs by Pandoc's
 * rule ([PandocDollarMathParser]): it closes when preceded by a non-space and not followed by a
 * digit. The opener here is stricter than Pandoc's, never a `$` before a digit, so a line still
 * streaming `costs $16/TB and` is never closed into math: currency stays literal while it streams.
 */
private fun repairOpenInlineMath(text: String): String? {
    val lineStart = text.lastIndexOf('\n') + 1
    val line = text.substring(lineStart)
    val opener = findUnclosedInlineMathOpener(line)
    if (opener < 0) return null

    val body = line.substring(opener + 1)
    if (!isLikelyInlineMathBody(body)) return null
    return text + "$"
}

private fun findUnclosedInlineMathOpener(line: String): Int {
    var opener = -1
    var i = 0
    while (i < line.length) {
        if (isSingleDollarAt(line, i) && !line.isInsideInlineCodeAt(i)) {
            when {
                opener >= 0 && canCloseInlineMathAt(line, i) -> opener = -1
                canOpenInlineMathAt(line, i) -> opener = i
            }
        }
        i++
    }
    return opener
}

private fun isSingleDollarAt(line: String, index: Int): Boolean {
    if (line[index] != '$' || line.isEscapedAt(index)) return false
    if (index > 0 && line[index - 1] == '$') return false
    if (index + 1 < line.length && line[index + 1] == '$') return false
    return true
}

private fun canOpenInlineMathAt(line: String, index: Int): Boolean {
    val next = index + 1
    if (next >= line.length) return false
    if (line[next].isWhitespace() || line[next].isDigit()) return false
    if (index > 0 && line[index - 1].isWordChar()) return false
    return true
}

private fun canCloseInlineMathAt(line: String, index: Int): Boolean {
    if (index == 0 || line[index - 1].isWhitespace()) return false
    return index + 1 >= line.length || !line[index + 1].isDigit()
}

private fun isLikelyInlineMathBody(body: String): Boolean = when {
    body.isBlank() || body.last().isWhitespace() -> false
    body.any { it == '$' || it == '\n' } -> false
    body.any { it in "\\^_{}=+-*/<>(),[]" } -> true
    else -> body.isSimpleMathVariable()
}

private fun String.isSimpleMathVariable(): Boolean {
    if (length > MAX_SIMPLE_INLINE_MATH_CHARS || !all { it.isLetter() }) return false
    if (all { it.isUpperCase() }) return false
    return length == 1 || any { it.isLowerCase() }
}

private fun repairDanglingLinkOrImage(text: String): String {
    val lineStart = text.lastIndexOf('\n') + 1
    val line = text.substring(lineStart)
    val open = findLastUnescapedOutsideInlineCode(line, '[')
    if (open < 0) return text
    val close = findNextUnescaped(line, ']', open + 1)
    if (close >= 0 && !line.hasIncompleteDestination(close + 1)) return text

    val absoluteOpen = lineStart + open
    if (text.getOrNull(absoluteOpen - 1) == '!') return text.substring(0, absoluteOpen - 1)
    val labelEnd = if (close < 0) line.length else close
    return text.substring(0, absoluteOpen) + line.substring(open + 1, labelEnd)
}

private fun String.hasIncompleteDestination(start: Int): Boolean =
    getOrNull(start) == '(' && findNextUnescaped(this, ')', start + 1) < 0

private fun inlineMarkdownClosersForLastLine(text: String): String {
    val line = text.substringAfterLast('\n')
    if (line.isEmpty() || line.isCodeFenceMarkerLine()) return ""
    return InlineClosers(text, line).scan()
}

private class InlineClosers(private val text: String, private val line: String) {
    private val stack = mutableListOf<String>()

    fun scan(): String {
        var index = 0
        while (index < line.length) {
            index = when (line[index]) {
                '\\' -> index + 2
                '`' -> skipCode(index)
                '*', '_', '~' -> consumeMarker(index)
                else -> index + 1
            }
        }
        return buildString {
            for (i in stack.lastIndex downTo 0) append(stack[i])
        }
    }

    private fun skipCode(start: Int): Int {
        val width = backtickRunLength(line, start)
        if (text.isInsideInlineCodeAt(text.length - line.length + start)) return start + width
        val marker = "`".repeat(width)
        val close = line.indexOf(marker, startIndex = start + width)
        if (close >= 0) return close + width
        stack.add(marker)
        return line.length
    }

    private fun consumeMarker(index: Int): Int {
        val marker = markers.firstOrNull { line.startsWith(it, index) } ?: return index + 1
        when {
            stack.lastOrNull() == marker && canCloseMarker(line, index) -> stack.removeAt(stack.lastIndex)
            canOpenMarker(line, index, marker) -> stack.add(marker)
        }
        return index + marker.length
    }
}

// Match the longest delimiter first.
private val markers = listOf("***", "___", "**", "__", "~~", "*", "_")

private fun String.isCodeFenceMarkerLine(): Boolean {
    val leadingSpaces = takeWhile { it == ' ' }.length
    if (leadingSpaces > 3) return false
    val trimmed = drop(leadingSpaces)
    if (trimmed.isEmpty()) return false
    return trimmed.all { it == '`' } || trimmed.all { it == '~' }
}

private fun backtickRunLength(line: String, index: Int): Int {
    if (line[index] != '`') return 0
    var end = index
    while (end < line.length && line[end] == '`') end++
    return end - index
}

private fun canOpenMarker(line: String, index: Int, marker: String): Boolean {
    val next = line.getOrNull(index + marker.length) ?: return false
    if (next.isWhitespace()) return false
    val insideWord = line.getOrNull(index - 1)?.isLetterOrDigit() == true && next.isLetterOrDigit()
    return marker == "~~" || !insideWord
}

private fun canCloseMarker(line: String, index: Int): Boolean {
    return index > 0 && !line[index - 1].isWhitespace()
}

private fun findLastUnescapedOutsideInlineCode(text: String, target: Char): Int {
    var i = text.lastIndex
    while (i >= 0) {
        if (text[i] == target && text.isOutsideCodeAndUnescaped(i)) return i
        i--
    }
    return -1
}

private fun String.isOutsideCodeAndUnescaped(index: Int) = !isEscapedAt(index) && !isInsideInlineCodeAt(index)

private fun findNextUnescaped(text: String, target: Char, startIndex: Int): Int {
    var i = startIndex
    while (i < text.length) {
        if (text[i] == target && !text.isEscapedAt(i)) return i
        i++
    }
    return -1
}

private fun String.isEscapedAt(index: Int): Boolean {
    var slashCount = 0
    var i = index - 1
    while (i >= 0 && this[i] == '\\') {
        slashCount++
        i--
    }
    return slashCount % 2 == 1
}

private fun String.isInsideInlineCodeAt(index: Int): Boolean {
    var open = false
    var i = 0
    while (i < index) {
        if (this[i] == '`' && !isEscapedAt(i)) {
            open = !open
        }
        i++
    }
    return open
}

private fun Char.isWordChar(): Boolean = isLetterOrDigit() || this == '_'

private const val MAX_SIMPLE_INLINE_MATH_CHARS = 3
