@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * letta-mobile-d8lm4: Emmanuel's table reply, and a line quoting two prices, drawn by the shared
 * renderer (desktop and web draw it directly; Android's rich renderer parses with the same flavour)
 * at every checked width (360, 700, 760 and 1200 dp). The table draws as a table, its bold cells
 * bold and with no `**` left; it scrolls sideways where it is wider than the column and breaks out
 * into the spare lane where there is one; the prices keep their dollars and the bold between them.
 * Images land in build/markdown-table-snapshots for review.
 */
class ChatMarkdownTablesAndCurrencyRenderTest {
    @Test
    fun emmanuelsTableAndPricesAtEveryWidth() = WIDTHS.forEach(::render)

    private fun render(width: Dp) = runDesktopComposeUiTest(width = width.value.toInt(), height = HEIGHT) {
        val column = minOf(width, COLUMN)
        val lane = MarkdownBreakoutLane().apply {
            update(breakoutSpare(laneWidth = width - GUTTER * 2, columnMaxWidth = COLUMN, gutter = GUTTER))
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalMarkdownBreakoutLane provides lane) {
                SharedMaterialTheme(darkTheme = false) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        Box(Modifier.width(column)) { SharedMarkdownText(text = MESSAGE) }
                    }
                }
            }
        }
        waitUntil(timeoutMillis = PARSE_TIMEOUT_MILLIS) {
            onAllNodes(hasTestTag(SHARED_MARKDOWN_TABLE_TAG), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()

        val texts = onAllNodes(hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes().flatMap { it.texts() }
        assertTrue(texts.none { "**" in it.text }, "no literal ** at ${width.value} dp: ${texts.map { it.text }}")
        assertTrue(texts.none { it.text.contains("| Drives") }, "the table is not drawn as a paragraph of pipes")
        assertTrue(texts.any { "It costs \$1,560 vs \$2,040" in it.text }, "the prices keep their dollars")
        assertTrue(texts.any { it.isBold("72 TB for about \$2,040") }, "the bold between the prices stays bold")

        val inTable = hasAnyAncestor(hasTestTag(SHARED_MARKDOWN_TABLE_TAG))
        val cells = onAllNodes(inTable and hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.texts() }
        listOf("Drives", "Usable, RAIDZ2", "6 x 18 TB", "\$1,560", "\$2,040").forEach { cell ->
            assertTrue(cells.any { it.text.trim() == cell }, "cell $cell at ${width.value} dp: ${cells.map { it.text }}")
        }
        assertTrue(cells.any { it.isBold("72 TB") } && cells.any { it.isBold("108 TB") }, "bold inside cells")

        val table = onNodeWithTag(SHARED_MARKDOWN_TABLE_TAG, useUnmergedTree = true).getBoundsInRoot()
        val tableWidth = table.right - table.left
        val scrolls = onAllNodes(inTable and HORIZONTAL_SCROLL, useUnmergedTree = true).fetchSemanticsNodes()
            .any { node -> node.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.maxValue()?.let { it > 0f } == true }
        if (width < NARROW_BELOW) {
            assertEquals(column, tableWidth, "a narrow table stays in its column")
            assertTrue(scrolls, "and scrolls sideways at ${width.value} dp")
        } else {
            assertTrue(tableWidth >= column, "a wide window gives the table at least its column")
        }

        val out = File("build/markdown-table-snapshots").apply { mkdirs() }.resolve("table-and-prices-${width.value.toInt()}dp.png")
        ImageIO.write(onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", out)
        assertTrue(out.length() > 0)
    }

    private fun SemanticsNode.texts(): List<AnnotatedString> = config.getOrNull(SemanticsProperties.Text).orEmpty()

    private fun AnnotatedString.isBold(part: String): Boolean {
        val start = text.indexOf(part)
        if (start < 0) return false
        return spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.start <= start && it.end >= start + part.length }
    }

    private companion object {
        val WIDTHS = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        val COLUMN = 760.dp
        val GUTTER = 16.dp

        /** Below this the column is too narrow for the four-column table, which then scrolls. */
        val NARROW_BELOW = 700.dp
        const val HEIGHT = 900
        const val PARSE_TIMEOUT_MILLIS = 5_000L
        val HORIZONTAL_SCROLL = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        val MESSAGE = ChatMarkdownTablesAndCurrencyTest.EMMANUEL_REPLY +
            "\n\nIt costs \$1,560 vs \$2,040, that's \$16/TB and **72 TB for about \$2,040** total."
    }
}
