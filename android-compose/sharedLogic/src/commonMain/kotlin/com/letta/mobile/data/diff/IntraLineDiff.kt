package com.letta.mobile.data.diff

/** Computes word-level emphasis for adjacent removed and added runs in a unified diff. */
object IntraLineDiff {
    /**
     * Returns nonempty inclusive UTF-16 ranges keyed by position in [lines]. Consecutive removed
     * and following added lines are paired by index; unmatched or identical lines have no entry.
     */
    fun changedRanges(lines: List<DiffLine>): Map<Int, IntRange> {
        val result = mutableMapOf<Int, IntRange>()
        var index = 0
        while (index < lines.size) {
            index = if (lines[index].kind == DiffLineKind.Removed) {
                pairRun(lines, index, result)
            } else {
                index + 1
            }
        }
        return result
    }

    /** Pairs the removed run starting at [start] with the added run after it; returns the next index. */
    private fun pairRun(lines: List<DiffLine>, start: Int, result: MutableMap<Int, IntRange>): Int {
        val addedStart = runEnd(lines, start, DiffLineKind.Removed)
        val end = runEnd(lines, addedStart, DiffLineKind.Added)
        repeat(minOf(addedStart - start, end - addedStart)) { offset ->
            val removed = start + offset
            val added = addedStart + offset
            val ranges = changedPair(lines[removed].text, lines[added].text)
            ranges.first?.let { result[removed] = it }
            ranges.second?.let { result[added] = it }
        }
        return end
    }

    private fun runEnd(lines: List<DiffLine>, start: Int, kind: DiffLineKind): Int {
        var end = start
        while (end < lines.size && lines[end].kind == kind) end++
        return end
    }

    private fun changedPair(old: String, new: String): Pair<IntRange?, IntRange?> {
        val oldTokens = TokenizedLine(old)
        val newTokens = TokenizedLine(new)
        val prefix = commonPrefix(oldTokens, newTokens)
        val suffix = commonSuffix(oldTokens, newTokens, prefix)
        return oldTokens.span(prefix, oldTokens.size - suffix) to newTokens.span(prefix, newTokens.size - suffix)
    }

    private fun commonPrefix(a: TokenizedLine, b: TokenizedLine): Int {
        val limit = minOf(a.size, b.size)
        var count = 0
        while (count < limit && a.text(count) == b.text(count)) count++
        return count
    }

    /** Matching tokens at the end, never overlapping the shared [prefix]. */
    private fun commonSuffix(a: TokenizedLine, b: TokenizedLine, prefix: Int): Int {
        val limit = minOf(a.size, b.size) - prefix
        var count = 0
        while (count < limit && a.text(a.size - 1 - count) == b.text(b.size - 1 - count)) count++
        return count
    }

    private class TokenizedLine(private val line: String) {
        private val ranges: List<IntRange> = tokenize(line)
        val size: Int get() = ranges.size

        fun text(index: Int): String = line.substring(ranges[index])

        /** The characters covered by tokens [from] until [until], or null when that span is empty. */
        fun span(from: Int, until: Int): IntRange? =
            if (from < until) ranges[from].first..ranges[until - 1].last else null
    }
}

/** Splits [text] into runs of whitespace, word characters, or other symbols. */
private fun tokenize(text: String): List<IntRange> {
    val result = mutableListOf<IntRange>()
    var start = 0
    while (start < text.length) {
        val end = tokenEnd(text, start)
        result.add(start until end)
        start = end
    }
    return result
}

private fun tokenEnd(text: String, start: Int): Int {
    val kind = tokenKind(text[start])
    var end = nextCharacter(text, start)
    while (end < text.length && tokenKind(text[end]) == kind) end = nextCharacter(text, end)
    return end
}

/** Advances past one character, keeping a surrogate pair together. */
private fun nextCharacter(text: String, index: Int): Int =
    if (startsSurrogatePair(text, index)) index + 2 else index + 1

private fun startsSurrogatePair(text: String, index: Int): Boolean =
    text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()

private fun tokenKind(char: Char): Int = when {
    char.isWhitespace() -> 0
    char.isLetterOrDigit() || char == '_' -> 1
    else -> 2
}
