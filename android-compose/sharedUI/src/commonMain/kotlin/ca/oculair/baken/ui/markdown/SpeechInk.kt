package ca.oculair.baken.ui.markdown

import ca.oculair.baken.ui.markdown.speech.asideReached
import ca.oculair.baken.ui.markdown.speech.spokenCounts
import ca.oculair.baken.ui.markdown.speech.SpeechIndex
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

internal class SpeechInk(val index: SpeechIndex, spoken: String, edge: State<Int>) {
    private val counts = spokenCounts(spoken)
    val progress = androidx.compose.runtime.derivedStateOf { counts[edge.value.coerceIn(counts.indices)] }
}
internal val LocalSpeechInk = compositionLocalOf<SpeechInk?> { null }

/** Dim only the unspoken suffix, leaving the original glyphs and accessibility tree intact. */
@Composable
internal fun Modifier.speechInk(text: String, offset: Int, layout: () -> TextLayoutResult?): Modifier {
    val ink = LocalSpeechInk.current ?: return this
    val block = remember(ink.index, text, offset) { ink.index.block(offset, text) }
    val progress = remember(ink, block) {
        androidx.compose.runtime.derivedStateOf { block.edge(ink.progress.value) }
    }
    return followSpeech(ink, block, layout).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        val shape = layout()
        val edge = progress.value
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

/** A silent Markdown block shares the preceding paragraph's playback boundary. */
@Composable
fun SpeechAside(model: MarkdownComponentModel, content: @Composable () -> Unit) {
    val ink = LocalSpeechInk.current
    val boundary = ink?.index?.start(model.node.startOffset) ?: 0
    Box(Modifier.graphicsLayer {
        alpha = if (ink == null || asideReached(ink.progress.value, boundary)) 1f else 0.45f
    }) { content() }
}
