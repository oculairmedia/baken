package ca.oculair.baken.ui.markdown.speech

import kotlin.test.Test
import kotlin.test.assertEquals

class SpeechIndexTest {
    @Test
    fun onlyOneBlockOwnsEachLineAcrossTwoPieces() {
        val rows = List(3) { SpeechBlock("abcdefghi", it * 3, "abc") }
        val requests = mutableListOf<Int>()
        for (piece in listOf(0..4, 4..9)) {
            for (progress in piece) {
                val active = rows.indices.filter { rows[it].cursor(progress) != null }
                assertEquals(if (progress == 9) 0 else 1, active.size)
                active.singleOrNull()?.takeUnless { requests.lastOrNull() == it }?.let(requests::add)
            }
        }
        assertEquals(listOf(0, 1, 2), requests)
    }

    @Test
    fun cleanerCallsStayConstantAcrossFortyPieces() {
        var calls = 0
        val source = List(60) { "Go" }.joinToString("\n\n")
        val index = SpeechIndex(source) { calls++; it }
        val blocks = List(60) { index.block(it * 4, "Go") }
        val baseline = calls
        repeat(40) { piece ->
            val progress = piece * 2 + 1
            assertEquals(1, blocks.count { it.cursor(progress) != null })
            assertEquals(1, blocks[piece].edge(progress))
            assertEquals(baseline, calls)
        }
        assertEquals(61, calls)
    }
}
