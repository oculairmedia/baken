package ca.oculair.baken.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamingMarkdownEdgesTest {
    @Test
    fun codeFenceRepairTakesPriorityUpToFourLeadingSpaces() {
        val text = "    ```kt\n**[partial"
        assertEquals(text + "\n```", repairIncompleteMarkdownForStreaming(text))
        assertEquals(false, hasOpenMarkdownCodeFence("     ```kt"))
        assertEquals(false, hasOpenMarkdownCodeFence("```\n    ```more"))
        assertEquals("  ``", repairIncompleteMarkdownForStreaming("  ``"))
    }

    @Test
    fun inlineRepairRespectsEscapesCodeAndNestedMarkerOrder() {
        val text = "**see `abc*` \\* ~~[label](ht"
        assertEquals("**see `abc*` \\* ~~label~~**", repairIncompleteMarkdownForStreaming(text))
        assertEquals("a_b ***hi***", repairIncompleteMarkdownForStreaming("a_b ***hi"))
        assertEquals("**ok **", repairIncompleteMarkdownForStreaming("**ok ![bad"))
        assertEquals("**hi `more`", repairIncompleteMarkdownForStreaming("**hi `more"))
    }

    @Test
    fun mathSyntaxWinsOverVariableHeuristic() {
        assertEquals("\$FOO", repairIncompleteMarkdownForStreaming("\$FOO"))
        assertEquals("\$FOO_BAR$", repairIncompleteMarkdownForStreaming("\$FOO_BAR"))
        assertEquals("\$xy$", repairIncompleteMarkdownForStreaming("\$xy"))
        assertEquals("\$abcd", repairIncompleteMarkdownForStreaming("\$abcd"))
    }

    @Test
    fun matchingFenceRequiresBlankInfoAndAtLeastOpeningWidth() {
        val code = "````kt\n```\n~~~~\n````more\n`````\n\n"
        val math = "\\[\nx\n$$"
        val parsed = StreamingMarkdownDocumentParser.parse((code + math).replace("\n", "\r\n"))
        assertEquals(
            listOf(
                ParsedStreamingMarkdownBlock(StreamingMarkdownBlockKind.CodeFence, code, 0, true),
                ParsedStreamingMarkdownBlock(StreamingMarkdownBlockKind.DisplayMath, math, code.length, false),
            ),
            parsed,
        )
    }

    @Test
    fun indentedContinuationAfterBlankLineStartsItsOwnBlock() {
        val list = "1. text\n  more\n\n2. next\n\n"
        val tail = "  prose"
        val parsed = StreamingMarkdownDocumentParser.parse(list + tail)
        assertEquals(
            listOf(
                ParsedStreamingMarkdownBlock(StreamingMarkdownBlockKind.OrderedList, list, 0, true),
                ParsedStreamingMarkdownBlock(StreamingMarkdownBlockKind.Paragraph, tail, list.length, false),
            ),
            parsed,
        )
    }
}
