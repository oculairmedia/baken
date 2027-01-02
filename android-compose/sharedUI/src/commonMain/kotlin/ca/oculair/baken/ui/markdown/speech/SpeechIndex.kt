package ca.oculair.baken.ui.markdown.speech

/** Source-line boundaries measured in non-space speech characters, once per message revision. */
internal class SpeechIndex(source: String, clean: (String) -> String) {
    private val starts = IntArray(source.length + 1)
    private val expected = clean(source).filterNot(Char::isWhitespace)
    val length: Int get() = expected.length
    private val blocks = mutableMapOf<Int, SpeechBlock>()

    fun alignment(progress: Int): Boolean? = blocks.values.firstOrNull { it.cursor(progress) != null }?.aligned

    init {
        var offset = 0
        var count = 0
        var fenced = false
        for (line in source.split('\n')) {
            val end = offset + line.length + 1
            starts.fill(count, offset, end)
            val marker = line.trimStart().startsWith("```")
            if (marker) fenced = !fenced
            val prose = !marker && !fenced
            if (prose && line.isNotBlank()) count += clean(line).count { !it.isWhitespace() }
            offset = end
        }
    }

    fun start(offset: Int): Int = starts[offset.coerceIn(starts.indices)]

    fun block(offset: Int, rendered: String): SpeechBlock =
        SpeechBlock(expected, start(offset), rendered).also { blocks[offset] = it }
}

/** The cursor belongs to exactly one half-open block. Completed blocks never request scrolling. */
internal class SpeechBlock(expected: String, private val start: Int, rendered: String) {
    private val length = rendered.length
    private val glyphs = rendered.indices.filterNot { rendered[it].isWhitespace() }
    val aligned = expected.startsWith(rendered.filterNot(Char::isWhitespace), start)
    private val end = start + glyphs.size

    fun edge(progress: Int): Int = when {
        progress <= start -> 0
        progress >= end || !aligned -> length
        else -> glyphs[progress - start - 1] + 1
    }

    fun cursor(progress: Int): Int? = if (progress in start until end) glyphs[progress - start] else null
}

internal fun spokenCounts(spoken: String): IntArray {
    var count = 0
    return IntArray(spoken.length + 1) { offset ->
        if (offset > 0 && !spoken[offset - 1].isWhitespace()) count++
        count
    }
}

internal fun asideReached(edge: Int, boundary: Int): Boolean = edge >= boundary
