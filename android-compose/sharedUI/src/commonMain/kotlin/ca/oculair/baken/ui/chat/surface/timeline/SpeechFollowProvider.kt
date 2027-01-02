package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.markdown.LocalSpeechFollow
import ca.oculair.baken.ui.markdown.SpeechFollow
import kotlinx.coroutines.flow.map

/** Let the spoken line own positioning only while the reader still follows the tail. */
@Composable
internal fun SpeechFollowProvider(follow: PagedFollow, content: @Composable () -> Unit) {
    val handle = LocalVoiceMode.current
    val active = remember(handle) { handle?.spokenMessage?.map { it != null } }?.collectAsState(false)?.value == true
    DisposableEffect(follow, active) {
        follow.speaking = active
        onDispose { follow.speaking = false }
    }
    val driver = remember(follow) {
        SpeechFollow { _, scroll -> if (follow.following) follow.ownScroll(scroll) }
    }
    CompositionLocalProvider(LocalSpeechFollow provides driver, content = content)
}
