package com.letta.mobile.data.diff

import kotlin.test.Test
import kotlin.test.assertEquals

class IntraLineDiffTest {
    private fun changes(vararg lines: String): Map<Int, IntRange> =
        IntraLineDiff.changedRanges(UnifiedDiff.parse(lines.joinToString("\n")))

    @Test
    fun pairsEqualRunsByPosition() {
        assertEquals(
            mapOf(0 to 4..6, 1 to 4..6, 2 to 4..6, 3 to 4..6),
            changes("-one old", "-two old", "+one new", "+two new"),
        )
    }

    @Test
    fun leavesExtraLinesUnpaired() {
        assertEquals(mapOf(0 to 0..2, 2 to 0..2), changes("-old", "-extra", "+new"))
        assertEquals(mapOf(0 to 0..2, 1 to 0..2), changes("-old", "+new", "+extra"))
    }

    @Test
    fun pureInsertionAndDeletionHaveNoEmphasis() {
        assertEquals(emptyMap(), changes("+new", "+more"))
        assertEquals(emptyMap(), changes("-old", "-more"))
    }

    @Test
    fun highlightsWhitespaceChanges() {
        assertEquals(mapOf(0 to 3..3, 1 to 3..4), changes("-one two", "+one  two"))
    }

    @Test
    fun identicalLinesHaveNoEmphasis() {
        assertEquals(emptyMap(), changes("-same text", "+same text"))
    }

    @Test
    fun unicodeRangesDoNotSplitSurrogatePairs() {
        assertEquals(mapOf(0 to 2..3, 1 to 2..3), changes("-a \uD83D\uDE00 z", "+a \uD83D\uDE01 z"))
        assertEquals(mapOf(0 to 0..3, 1 to 0..3), changes("-caf\u00e9", "+caf\u00ea"))
    }

    @Test
    fun contextAndOtherBoundariesAreNeverPaired() {
        assertEquals(emptyMap(), changes("-old", " unchanged", "+new"))
        assertEquals(mapOf(2 to 0..2, 3 to 0..2), changes("-old", " context", "-old", "+new"))
    }

    @Test
    fun insertionWithinPairOnlyHighlightsNonEmptyRange() {
        assertEquals(mapOf(1 to 4..7), changes("-one two", "+one new two"))
    }
}
