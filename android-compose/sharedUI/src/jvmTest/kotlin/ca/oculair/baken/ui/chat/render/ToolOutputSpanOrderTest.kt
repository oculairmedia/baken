package ca.oculair.baken.ui.chat.render

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolOutputSpanOrderTest {
    @Test
    fun codeReservesCommentsAndStringsBeforeRecognizingKeywordsCallsAndPunctuation() {
        assertEquals(
            listOf(
                "StringLiteral@7:'//3'", "Comment@13:/*4*/", "Comment@19://fun()",
                "Keyword@0:fun", "Number@6:2", "Function@4:f",
                "Punctuation@5:(", "Punctuation@12:)",
            ),
            spans("fun f(2'//3')/*4*/ //fun()", ToolOutputHighlightMode.Code),
        )
    }

    @Test
    fun hashCommentsDependOnLanguageAndOpenQuotesConsumeTheRest() {
        val text = "# 7\n`a\\`/*"
        assertEquals(
            listOf("Comment@0:# 7", "StringLiteral@4:`a\\`/*"),
            spans(text, ToolOutputHighlightMode.Code, "python"),
        )
        assertEquals(
            listOf("StringLiteral@4:`a\\`/*", "Number@2:7"),
            spans(text, ToolOutputHighlightMode.Code),
        )
    }

    @Test
    fun shellKeepsLogPriorityAndOverlappingCommandSpans() {
        assertEquals(
            listOf(
                "Error@18:ERROR", "Warning@13:WARN", "Success@9:OK", "Number@2:1",
                "Prompt@0:$ ", "Keyword@2:1", "Literal@5:--a",
                "Prompt@24:PS> ", "Keyword@28:ok2", "Prompt@32:> ",
            ),
            spans("$ 1  --a OK\n WARN ERROR\nPS> ok2\n> ", ToolOutputHighlightMode.Shell),
        )
    }

    @Test
    fun tableIncludesNumbersInsideHeader() {
        assertEquals(
            listOf("Header@0:A 2", "Number@2:2", "Number@4:3.5"),
            spans("A 2\n3.5", ToolOutputHighlightMode.Table),
        )
    }

    @Test
    fun jsonKeepsEvenIncompleteExponentAndFraction() {
        assertEquals(
            listOf("Number@0:-1.2E+3", "Number@8:5e-", "Number@12:4."),
            spans("-1.2E+3 5e- 4.", ToolOutputHighlightMode.Json),
        )
    }

    @Test
    fun budgetAppliesInPassOrderEvenWhenLastErrorIsAfterAllNumbers() {
        val numbers = "1 ".repeat(ToolOutputMaxHighlightSpans)
        val result = spans(numbers + "ERROR", ToolOutputHighlightMode.Log)
        assertEquals(ToolOutputMaxHighlightSpans, result.size)
        assertEquals("Error@${numbers.length}:ERROR", result.first())
        assertEquals("Number@${numbers.length - 4}:1", result.last())
    }

    private fun spans(text: String, mode: ToolOutputHighlightMode, language: String = "kotlin") =
        highlightToolOutputText(text, mode, language).map {
            "${it.kind}@${it.start}:${text.substring(it.start, it.end)}"
        }
}
