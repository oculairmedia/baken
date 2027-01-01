package ca.oculair.baken.ui.markdown

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import ca.oculair.baken.ui.chat.surface.composer.blockEdges
import ca.oculair.baken.ui.chat.surface.composer.speakableReply
import ca.oculair.baken.ui.chat.surface.composer.spokenCharacters
import ca.oculair.baken.ui.chat.surface.composer.spokenReply
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.theme.LocalReducedMotion
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import kotlinx.coroutines.flow.map

/** Android and shared Markdown use the same paragraph and layout callback. */
@Composable
fun SpeechParagraph(model: MarkdownComponentModel) = GestureMarkdownParagraph(model, null)

internal class SpeechInk(val clean: String, val spoken: String, val edge: State<Int>)
internal val LocalSpeechInk = compositionLocalOf<SpeechInk?> { null }

/** Filter before crossing into Compose so a different message never invalidates this row. */
@Composable
internal fun rememberSpeechInk(id: String?, text: String): SpeechInk? {
    val handle = LocalVoiceMode.current ?: return null
    if (id == null) return null
    val flow = remember(handle, id) { handle.spokenMessage.map { row -> row?.takeIf { it.id == id } } }
    val row by flow.collectAsState(null)
    val pieces = row?.takeIf { it.id == id }?.segments ?: return null
    val animate = !LocalReducedMotion.current
    val now = remember(handle) { mutableLongStateOf(handle.cardFeed.now()) }
    LaunchedEffect(animate, handle) {
        if (animate) while (true) withInfiniteAnimationFrameNanos { now.longValue = handle.cardFeed.now() }
    }
    val clean = remember(text) { speakableReply(text) }
    return remember(clean, pieces, animate) {
        SpeechInk(clean, spokenReply(pieces), derivedStateOf { spokenCharacters(pieces, now.longValue, animate) })
    }
}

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
