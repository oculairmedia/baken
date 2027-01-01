package ca.oculair.baken.ui.markdown

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.flow.collectLatest

/** The timeline owns the decision to follow or leave the viewport alone. */
internal fun interface SpeechFollow {
    suspend fun move(scroll: suspend () -> Unit)
}

internal val LocalSpeechFollow = staticCompositionLocalOf<SpeechFollow?> { null }

@Composable
internal fun Modifier.followSpeech(ink: SpeechInk, edges: IntArray, layout: () -> TextLayoutResult?): Modifier {
    val follow = LocalSpeechFollow.current ?: return this
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(ink, edges, follow) {
        snapshotFlow { layout()?.lineAt(edges[ink.edge.value.coerceIn(edges.indices)]) }.collectLatest { line ->
            if (line != null) follow.move { requester.bringIntoView(line) }
        }
    }
    return bringIntoViewRequester(requester)
}

private fun TextLayoutResult.lineAt(edge: Int): Rect? {
    if (edge !in 1..layoutInput.text.length) return null
    val line = getLineForOffset(edge - 1)
    return Rect(0f, getLineTop(line), size.width.toFloat(), getLineBottom(line))
}
