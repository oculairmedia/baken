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
            if (lines[index].kind != DiffLineKind.Removed) {
                index++
                continue
            }
            val removedStart = index
            while (index < lines.size && lines[index].kind == DiffLineKind.Removed) index++
            val addedStart = index
            while (index < lines.size && lines[index].kind == DiffLineKind.Added) index++
            val count = minOf(addedStart - removedStart, index - addedStart)
            for (offset in 0 until count) {
                val removed = removedStart + offset
                val added = addedStart + offset
                val (oldRange, newRange) = changedPair(lines[removed].text, lines[added].text)
                if (oldRange != null) result[removed] = oldRange
                if (newRange != null) result[added] = newRange
            }
        }
        return result
    }

    private fun changedPair(old: String, new: String): Pair<IntRange?, IntRange?> {
        val oldTokens = tokens(old)
        val newTokens = tokens(new)
        var prefix = 0
        while (prefix < oldTokens.size && prefix < newTokens.size &&
            old.substring(oldTokens[prefix]) == new.substring(newTokens[prefix])
        ) prefix++
        var oldEnd = oldTokens.size
        var newEnd = newTokens.size
        while (oldEnd > prefix && newEnd > prefix &&
            old.substring(oldTokens[oldEnd - 1]) == new.substring(newTokens[newEnd - 1])
        ) {
            oldEnd--
            newEnd--
        }
        val oldRange = if (prefix < oldEnd) oldTokens[prefix].first..oldTokens[oldEnd - 1].last else null
        val newRange = if (prefix < newEnd) newTokens[prefix].first..newTokens[newEnd - 1].last else null
        return oldRange to newRange
    }

    private fun tokens(text: String): List<IntRange> {
        val result = mutableListOf<IntRange>()
        var start = 0
        while (start < text.length) {
            val kind = tokenKind(text[start])
            var end = nextCharacter(text, start)
            while (end < text.length && tokenKind(text[end]) == kind) end = nextCharacter(text, end)
            result.add(start until end)
            start = end
        }
        return result
    }

    private fun nextCharacter(text: String, index: Int): Int =
        if (text[index] in '\uD800'..'\uDBFF' && index + 1 < text.length && text[index + 1] in '\uDC00'..'\uDFFF') {
            index + 2
        } else {
            index + 1
        }

    private fun tokenKind(char: Char): Int = when {
        char.isWhitespace() -> 0
        char.isLetterOrDigit() || char == '_' -> 1
        else -> 2
    }
}
