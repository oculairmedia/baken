package ca.oculair.baken.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownStreamTransitionTest {
    @Test
    fun firstPartialRowPromotesTableAfterProseButWhitespaceDoesNot() {
        val intro = "intro\n"
        val header = "|a|b|\n|-|-|\n"
        val prefix = intro + header
        assertEquals(0, findLastSafeBoundary(prefix + " \t"))
        for (partial in listOf("|", "|1", "|1|2|", "next")) {
            assertEquals(prefix.length, findLastSafeBoundary(prefix + partial))
        }
        assertEquals(listOf(intro, header), splitMarkdownBlocks(prefix).map { it.text })
        assertEquals(listOf(intro, header + "next"), splitMarkdownBlocks(prefix + "next").map { it.text })
    }

    @Test
    fun completedTableSplitsFromUnterminatedProseAndKeepsItsKey() {
        val table = "|a|b|\n|-|-|\n|1|2|\n"
        val expected = MarkdownBlock("blk-0-${table.hashCode()}", table)
        for (tail in listOf("", "next", "next\n", "next\n\n")) {
            assertEquals(expected, splitMarkdownBlocks(table + tail).first())
        }
    }

    @Test
    fun mixedFencesKeepIndependentParityEvenMidLine() {
        val prefix = "intro\n\n"
        val tail = "mid```\n$$\n```\n\n"
        assertEquals(prefix.length, findLastSafeBoundary(prefix + tail))
        assertEquals(true, tailHasOpenBlockFence(tail + "\\$$"))
        assertEquals(false, tailHasOpenBlockFence(tail + "\\\\$$"))
    }

    @Test
    fun adjacentFencesConsumePaddingAndIgnoreEscapedMathClose() {
        val code = "```kt\n\n```\n"
        val math = "$$\nx\\$$\n\n$$\n\n\n"
        val blocks = splitMarkdownBlocks("lead\n" + code + math + "next")
        assertEquals(listOf("lead\n", code, math, "next"), blocks.map { it.text })
    }
}
