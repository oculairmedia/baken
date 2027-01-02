package ca.oculair.baken.ui.markdown

import ca.oculair.baken.ui.markdown.speech.SpeechBlock
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.flow.collectLatest

/** The timeline owns the decision to follow or leave the viewport alone. */
internal fun interface SpeechFollow {
    suspend fun move(line: Rect, scroll: suspend () -> Unit)
}

internal val LocalSpeechFollow = staticCompositionLocalOf<SpeechFollow?> { null }

@Composable
internal fun Modifier.followSpeech(ink: SpeechInk, block: SpeechBlock, layout: () -> TextLayoutResult?): Modifier {
    val follow = LocalSpeechFollow.current ?: return this
    val requester = remember { BringIntoViewRequester() }
    val current = rememberUpdatedState { block.cursor(ink.progress.value)?.let { layout()?.lineAt(it) } }
    LaunchedEffect(requester, follow) {
        snapshotFlow { current.value() }.collectLatest { line ->
            if (line != null) follow.move(line) { requester.bringIntoView(line) }
        }
    }
    return bringIntoViewRequester(requester)
}

private fun TextLayoutResult.lineAt(edge: Int): Rect? {
    if (edge !in layoutInput.text.indices) return null
    val line = getLineForOffset(edge)
    return Rect(0f, getLineTop(line), size.width.toFloat(), getLineBottom(line))
}
