package ca.oculair.baken.ui.markdown

import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * letta-mobile-d8lm4: Emmanuel's reply (Android, 2026-12-19) rendered its GFM table as one paragraph
 * of pipes with `**` leaking from the cells, and its prices lost their dollars to inline math. These
 * parse the message the way every renderer does: the chat flavour over [prepareChatMarkdown] (the
 * shared renderer and the Android rich renderer alike), and the block parsers that cut a message
 * into keyed blocks (the settled document and the streaming partition).
 */
class ChatMarkdownTablesAndCurrencyTest {
    @Test
    fun `a table right under a line of prose parses as a table with bold cells`() =
        assertEmmanuelsTable(EMMANUEL_REPLY)

    @Test
    fun `a table after a blank line parses as a table with bold cells`() =
        assertEmmanuelsTable(EMMANUEL_REPLY.replaceFirst(":\n", ":\n\n"))

    @Test
    fun `a table with CRLF line endings parses as a table with bold cells`() =
        assertEmmanuelsTable(EMMANUEL_REPLY.replace("\n", "\r\n"))

    @Test
    fun `a table with CRLF line endings after a blank line parses as a table`() =
        assertEmmanuelsTable(EMMANUEL_REPLY.replaceFirst(":\n", ":\n\n").replace("\n", "\r\n"))

    @Test
    fun `the block document gives the table its own block`() {
        val blocks = StreamingMarkdownDocumentState().update(EMMANUEL_REPLY).blocks
        assertEquals(listOf(StreamingMarkdownBlockKind.Paragraph, StreamingMarkdownBlockKind.Table), blocks.map { it.kind })
        assertEquals(EMMANUEL_TABLE, blocks[1].source)
        assertTrue(blocks[1].source.looksLikeMarkdownTable())
        assertEmmanuelsTable(blocks[1].source)
    }

    @Test
    fun `a settled table block parses with its header and every row`() {
        val table = checkNotNull(parseMarkdownTable(StreamingMarkdownDocumentState().update(EMMANUEL_REPLY).blocks[1].source))
        assertEquals(listOf("Drives", "Raw", "Usable, RAIDZ2", "Cost"), table.header)
        assertEquals(listOf("**72 TB**", "**108 TB**"), table.rows.map { it.cells[2] })
    }

    @Test
    fun `a table still streaming in under prose keeps its own block`() {
        val state = StreamingMarkdownDocumentState()
        var lastKinds = emptyList<StreamingMarkdownBlockKind>()
        EMMANUEL_REPLY.indices.forEach { end ->
            lastKinds = state.update(EMMANUEL_REPLY.substring(0, end + 1)).blocks.map { it.kind }
        }
        assertEquals(listOf(StreamingMarkdownBlockKind.Paragraph, StreamingMarkdownBlockKind.Table), lastKinds)
    }

    @Test
    fun `the streaming partition commits the table under prose as its own block`() {
        val text = "${EMMANUEL_REPLY}That's the trade-off."
        val boundary = findLastSafeBoundary(text)
        assertEquals("That's the trade-off.", text.substring(boundary))
        val blocks = splitMarkdownBlocks(text.substring(0, boundary))
        assertEquals(listOf("Here's the math:\n", EMMANUEL_TABLE), blocks.map { it.text })
    }

    @Test
    fun `the streaming partition commits each finished row of a table under prose`() {
        val firstRow = EMMANUEL_REPLY.substringBefore("| 8 x 18 TB")
        assertEquals(firstRow.length, findLastSafeBoundary(firstRow))
    }

    @Test
    fun `prepare opens a blank line only before a table under prose`() {
        assertEquals("Here's the math:\n\n$EMMANUEL_TABLE", prepareChatMarkdown(EMMANUEL_REPLY))
        assertEquals("a | b\nc", prepareChatMarkdown("a | b\nc"))
        val fenced = "```\nx\n| a | b |\n|---|---|\n```"
        assertEquals(fenced, prepareChatMarkdown(fenced))
        assertEquals("Line\n\n| a |\n|---|", prepareChatMarkdown("Line\r\n| a |\r\n|---|"))
    }

    @Test
    fun `prepare separates a table from prose that itself has a pipe`() {
        val underPipedProse = "Choose A | B:\n| a | b |\n|---|---|\n| 1 | 2 |"
        assertEquals("Choose A | B:\n\n| a | b |\n|---|---|\n| 1 | 2 |", prepareChatMarkdown(underPipedProse))
        val table = "| a | b |\n|---|---|\n| 1 | 2 |\n| x | y |\n|---|---|"
        assertEquals(table, prepareChatMarkdown(table), "a separator-shaped row inside a table opens nothing")
    }

    @Test
    fun `prepare leaves a header indented as code alone`() {
        val code = "Example:\n    | a | b |\n    |---|---|"
        assertEquals(code, prepareChatMarkdown(code))
    }

    @Test
    fun `prepare closes a code fence only on a matching run at least as long`() {
        val code = "````\n```\nnote\n| a | b |\n|---|---|\n````\nafter\n| c |\n|---|"
        assertEquals("````\n```\nnote\n| a | b |\n|---|---|\n````\nafter\n\n| c |\n|---|", prepareChatMarkdown(code))
        val info = "```\n``` kotlin\nnote\n| a |\n|---|\n```"
        assertEquals(info, prepareChatMarkdown(info), "a fence line with an info string does not close")
    }

    @Test
    fun `prices on one line stay text and keep the bold between them`() {
        assertCurrencyStaysText("It costs \$1,560 vs \$2,040.")
        assertCurrencyStaysText("That's \$16/TB and **72 TB for about \$2,040** total.")
        assertCurrencyStaysText("Budget \$5 - \$10 per drive, *maybe \$12*.")
    }

    @Test
    fun `the bold between two prices is bold`() {
        val text = "That's \$16/TB and **72 TB for about \$2,040** total."
        val strong = parse(text).all(MarkdownElementTypes.STRONG).single()
        assertEquals("**72 TB for about \$2,040**", strong.getTextInNode(text).toString())
    }

    @Test
    fun `real inline math still parses as math`() {
        assertEquals(listOf("\$x^2\$"), mathIn("We have \$x^2\$ here.", GFMElementTypes.INLINE_MATH))
        assertEquals(listOf("\$\\alpha\$"), mathIn("Let \$\\alpha\$ be the rate.", GFMElementTypes.INLINE_MATH))
        assertEquals(listOf("\$a+b\$", "\$c\$"), mathIn("\$a+b\$ and \$c\$.", GFMElementTypes.INLINE_MATH))
        assertEquals(listOf("\$\$E = mc^2\$\$"), mathIn("Then \$\$E = mc^2\$\$ holds.", GFMElementTypes.BLOCK_MATH))
    }

    @Test
    fun `a dollar that cannot close leaves the opener literal`() {
        // Pandoc: the closer must follow a non-space and must not precede a digit.
        assertEquals(emptyList(), mathIn("\$x \$ y", GFMElementTypes.INLINE_MATH))
        assertEquals(emptyList(), mathIn("\$x\$2 more", GFMElementTypes.INLINE_MATH))
        assertEquals(emptyList(), mathIn("\$ x\$", GFMElementTypes.INLINE_MATH))
        assertEquals(emptyList(), mathIn("\$x\nand y\$", GFMElementTypes.INLINE_MATH))
    }

    @Test
    fun `streaming repair never closes currency into math`() {
        listOf(
            "It costs \$1,560 vs \$2,040",
            "That's \$16/TB and **72 TB for about \$2,040",
            "That's \$16/TB and",
        ).forEach { tail ->
            assertTrue(repairIncompleteMarkdownForStreaming(tail).count { it == '$' } == tail.count { it == '$' }, tail)
        }
        assertEquals("Let \$x_i\$", repairIncompleteMarkdownForStreaming("Let \$x_i"))
    }

    @Test
    fun `an escaped double dollar is not a display math fence`() {
        assertEquals(false, tailHasOpenBlockFence("costs \\\$\$5"))
        assertEquals(true, tailHasOpenBlockFence("\$\$x = "))
    }

    private fun assertEmmanuelsTable(source: String) {
        val prepared = prepareChatMarkdown(source)
        val root = parse(prepared)
        val table = root.all(GFMElementTypes.TABLE).single()
        val header = table.children.single { it.type == GFMElementTypes.HEADER }
        assertEquals(
            listOf("Drives", "Raw", "Usable, RAIDZ2", "Cost"),
            header.children.filter { it.type == GFMTokenTypes.CELL }.map { it.getTextInNode(prepared).trim().toString() },
        )
        val rows = table.children.filter { it.type == GFMElementTypes.ROW }
        assertEquals(2, rows.size)
        val strong = table.all(MarkdownElementTypes.STRONG).map { it.getTextInNode(prepared).toString() }
        assertEquals(listOf("**72 TB**", "**108 TB**"), strong)
        assertEquals(emptyList(), table.all(GFMElementTypes.INLINE_MATH), "the cells' prices are text")
    }

    private fun assertCurrencyStaysText(text: String) {
        val root = parse(prepareChatMarkdown(text))
        assertEquals(emptyList(), root.all(GFMElementTypes.INLINE_MATH), text)
        assertEquals(emptyList(), root.all(GFMElementTypes.BLOCK_MATH), text)
    }

    private fun mathIn(text: String, type: IElementType): List<String> =
        parse(text).all(type).map { it.getTextInNode(text).toString() }

    private fun parse(text: String): ASTNode = MarkdownParser(ChatMarkdownFlavourDescriptor()).buildMarkdownTreeFromString(text)

    private fun ASTNode.all(type: IElementType): List<ASTNode> =
        (if (this.type == type) listOf(this) else emptyList()) + children.flatMap { it.all(type) }

    internal companion object {
        const val EMMANUEL_TABLE = "| Drives | Raw | Usable, RAIDZ2 | Cost |\n" +
            "|---|---|---|---|\n" +
            "| 6 x 18 TB | 108 TB | **72 TB** | \$1,560 |\n" +
            "| 8 x 18 TB | 144 TB | **108 TB** | \$2,040 |\n"
        const val EMMANUEL_REPLY = "Here's the math:\n$EMMANUEL_TABLE"
    }
}
