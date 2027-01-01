package ca.oculair.baken.ui.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import com.mikepenz.markdown.compose.components.MarkdownComponentModel

/** Android and shared Markdown use the same paragraph and layout callback. */
@Composable
fun SpeechParagraph(model: MarkdownComponentModel) = GestureMarkdownParagraph(model, null)

internal class SpeechInk(val clean: String, val spoken: String, val edge: State<Int>)
internal val LocalSpeechInk = compositionLocalOf<SpeechInk?> { null }

/** Dim only the unspoken suffix, leaving the original glyphs and accessibility tree intact. */
@Composable
internal fun Modifier.speechInk(text: String, layout: () -> TextLayoutResult?): Modifier {
    val ink = LocalSpeechInk.current ?: return this
    val edges = remember(ink, text) { blockEdges(ink.clean, ink.spoken, text) }
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        val shape = layout()
        val edge = edges[ink.edge.value.coerceIn(edges.indices)]
        drawContent()
        if (shape != null && edge < text.length && shape.layoutInput.text.text == text) {
            clipPath(shape.getPathForRange(edge, text.length)) {
                drawRect(Color.Black, alpha = 0.55f, blendMode = BlendMode.DstOut)
            }
        }
    }
}

/** Map the cleaner's offsets back to glyphs once per block, never on a playback frame. */
internal fun blockEdges(clean: String, spoken: String, rendered: String): IntArray {
    val expected = clean.filterNot(Char::isWhitespace)
    val actual = spoken.filterNot(Char::isWhitespace)
    val block = rendered.filterNot(Char::isWhitespace)
    val start = expected.indexOf(block)
    if (block.isEmpty() || start < 0 || expected.lastIndexOf(block) != start || !expected.startsWith(actual)) {
        // No unambiguous alignment: never point at a guessed word.
        return IntArray(spoken.length + 1) { rendered.length }
    }
    val glyphs = rendered.indices.filterNot { rendered[it].isWhitespace() }
    var count = 0
    return IntArray(spoken.length + 1) { offset ->
        if (offset > 0 && !spoken[offset - 1].isWhitespace()) count++
        when {
            count <= start -> 0
            count >= start + glyphs.size -> rendered.length
            else -> glyphs[count - start - 1] + 1
        }
    }
}
