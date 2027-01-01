package ca.oculair.baken.ui.markdown

import androidx.compose.foundation.layout.Box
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

internal class SpeechInk(val clean: String, val spoken: String, val edge: State<Int>, val cleanPrefix: (String) -> String = { it })
internal val LocalSpeechInk = compositionLocalOf<SpeechInk?> { null }

/** Dim only the unspoken suffix, leaving the original glyphs and accessibility tree intact. */
@Composable
internal fun Modifier.speechInk(text: String, prefix: String, layout: () -> TextLayoutResult?): Modifier {
    val ink = LocalSpeechInk.current ?: return this
    val edges = remember(ink, text, prefix) {
        val start = ink.cleanPrefix(prefix).count { !it.isWhitespace() }
        blockEdges(ink.clean, ink.spoken, text, start)
    }
    return followSpeech(ink, edges, layout).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        val shape = layout()
        val edge = edges[ink.edge.value.coerceIn(edges.indices)]
        drawContent()
        val hasSuffix = edge < text.length
        if (shape == null) return@drawWithContent
        val matchesLayout = shape.layoutInput.text.text == text
        if (hasSuffix && matchesLayout) {
            clipPath(shape.getPathForRange(edge, text.length)) {
                drawRect(Color.Black, alpha = 0.55f, blendMode = BlendMode.DstOut)
            }
        }
    }
}

/** Map the cleaner's offsets back to glyphs once per block, never on a playback frame. */
internal fun blockEdges(clean: String, spoken: String, rendered: String, start: Int = 0): IntArray {
    val expected = clean.filterNot(Char::isWhitespace)
    val actual = spoken.filterNot(Char::isWhitespace)
    val block = rendered.filterNot(Char::isWhitespace)
    val aligned = block.isNotEmpty() && expected.startsWith(block, start)
    val speechMatches = expected.startsWith(actual)
    if (!aligned || !speechMatches) return fallbackEdges(spoken, start, rendered.length)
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

/** A silent Markdown block shares the preceding paragraph's playback boundary. */
@Composable
fun SpeechAside(model: MarkdownComponentModel, content: @Composable () -> Unit) {
    val ink = LocalSpeechInk.current
    val boundary = remember(ink, model.content, model.node.startOffset) {
        ink?.cleanPrefix?.invoke(model.content.take(model.node.startOffset))?.length ?: 0
    }
    Box(Modifier.graphicsLayer {
        alpha = if (ink == null || asideReached(ink.edge.value, boundary)) 1f else 0.45f
    }) { content() }
}

internal fun asideReached(edge: Int, boundary: Int): Boolean = edge >= boundary

private fun fallbackEdges(spoken: String, start: Int, length: Int): IntArray {
    var heard = 0
    return IntArray(spoken.length + 1) { offset ->
        if (offset > 0 && !spoken[offset - 1].isWhitespace()) heard++
        if (heard > start) length else 0
    }
}
