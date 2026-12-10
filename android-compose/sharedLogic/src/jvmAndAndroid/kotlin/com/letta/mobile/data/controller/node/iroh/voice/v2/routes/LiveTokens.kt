package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

/**
 * A deliberately pessimistic count of the PersonaPlex SentencePiece tokens in [text]. The host cannot load the
 * vocabulary, and a system prompt that pins more than the voice server's `max_pinned_frames` (one frame per text
 * token, after the voice prompt) fails the call, so the handoff is sized with this instead of bytes.
 *
 * Measured against the real vocabulary the estimate is at least the true count for prose, code, identifiers and
 * CJK/Indic/Arabic text (see `docs/reference/contracts/voice-live-context/README` budget table). The adapter holds
 * the same function; `fixtures/token-estimates.json` pins both ports to identical results.
 */
internal fun estimateTokens(text: String): Int {
    val points = text.codePoints().toArray()
    var total = 0
    var index = 0
    while (index < points.size) {
        val kind = tokenClass(points[index])
        val end = runEnd(points, index, kind)
        total += when (kind) {
            TokenClass.Space -> if (end - index > 1) 1 else 0
            TokenClass.Word -> wordTokens(points, index, end)
            TokenClass.Punctuation -> end - index
            TokenClass.Other -> otherTokens(points[index])
        }
        index = end
    }
    return total + total / 8
}

private enum class TokenClass { Space, Word, Punctuation, Other }

private fun runEnd(points: IntArray, start: Int, kind: TokenClass): Int {
    if (kind == TokenClass.Punctuation || kind == TokenClass.Other) return start + 1
    var end = start
    while (end < points.size && tokenClass(points[end]) == kind) end++
    return end
}

private fun tokenClass(point: Int): TokenClass = when {
    point == ' '.code || point == '\t'.code || point == '\r'.code || point == 0x0B || point == 0x0C -> TokenClass.Space
    point < 128 && isAsciiAlphaNumeric(point) -> TokenClass.Word
    point < 128 -> TokenClass.Punctuation
    point != 0xD7 && point != 0xF7 && (point in 0xC0..0x24F || point in 0x370..0x4FF) -> TokenClass.Word
    else -> TokenClass.Other
}

private fun isAsciiAlphaNumeric(point: Int) = point in 'a'.code..'z'.code || point in 'A'.code..'Z'.code || point in '0'.code..'9'.code

private fun wordTokens(points: IntArray, start: Int, end: Int): Int {
    val length = end - start
    val plainLetters = (start until end).all { points[it] in 'a'.code..'z'.code || points[it] in 'A'.code..'Z'.code }
    return when {
        !plainLetters -> length
        length <= 6 -> 1
        else -> (length + 2) / 3
    }
}

private fun otherTokens(point: Int): Int = when {
    point < 0x800 -> 2
    point < 0x10000 -> 3
    else -> 5
}
