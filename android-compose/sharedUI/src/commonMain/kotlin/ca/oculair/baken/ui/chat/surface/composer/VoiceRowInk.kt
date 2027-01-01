package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ca.oculair.baken.ui.markdown.SpeechInk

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
