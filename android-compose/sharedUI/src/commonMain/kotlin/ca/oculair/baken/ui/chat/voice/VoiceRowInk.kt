package ca.oculair.baken.ui.chat.voice

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ca.oculair.baken.ui.markdown.SpeechInk
import ca.oculair.baken.ui.markdown.speech.SpeechIndex

/** Filter before crossing into Compose so a different message never invalidates this row. */
@Composable
internal fun rememberSpeechInk(id: String?, text: String, animate: Boolean): SpeechInk? {
    val handle = LocalVoiceMode.current ?: return null
    if (id == null) return null
    val aliases = LocalSpeechAliases.current[id].orEmpty()
    val flow = remember(handle, id, aliases) {
        handle.spokenMessage.map { row -> row?.takeIf { it.id == id || it.id in aliases } }
    }
    val row by flow.collectAsState(null)
    val pieces = remember(row, id, aliases) { messagePieces(row?.segments.orEmpty(), id, aliases) }
    if (pieces.isEmpty()) return null
    val edge = remember(handle) { PlaybackEdge() }
    val now = remember(handle) { mutableLongStateOf(handle.cardFeed.now()) }
    LaunchedEffect(animate, handle) {
        if (animate) while (true) withInfiniteAnimationFrameNanos { now.longValue = handle.cardFeed.now() }
    }
    val index = remember(text) { SpeechIndex(text, ::speakableReply) }
    val ink = remember(index, pieces, animate) {
        SpeechInk(index, spokenReply(pieces), derivedStateOf { edge.read(pieces, now.longValue, animate) })
    }
    androidx.compose.runtime.DisposableEffect(handle, ink, id) {
        handle.inkTrace.visible = VisibleInk(id, ink)
        onDispose { if (handle.inkTrace.visible?.ink === ink) handle.inkTrace.visible = null }
    }
    return ink
}

/** Per-message aliases only; a grouped run's union of names must never light all its replies. */
internal val LocalSpeechAliases = compositionLocalOf<Map<String, Set<String>>> { emptyMap() }
