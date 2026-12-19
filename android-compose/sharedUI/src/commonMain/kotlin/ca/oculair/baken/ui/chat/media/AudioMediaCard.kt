package ca.oculair.baken.ui.chat.media

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.media.MediaKind
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.media_audio
import ca.oculair.baken.ui.components.foundation.LettaIcon
import ca.oculair.baken.ui.icons.LettaIcons
import org.jetbrains.compose.resources.stringResource

/**
 * An audio attachment: its name, then the shared transport row. Nothing loads until Play; the
 * player is released when the card leaves the timeline, and paused while scrolled out of view.
 */
@Composable
internal fun AudioMediaCard(attachment: UiMediaAttachment, shape: Shape, modifier: Modifier = Modifier) {
    val source = attachment.playbackSource()
    val playback = rememberMediaItemPlayback(source, MediaKind.Audio)
    val state by playback.collectState()
    val unavailable = playbackUnavailableReason(source)
    MediaFrame(
        shape = shape,
        modifier = modifier
            .testTag(MediaTestTags.AUDIO_CARD)
            .pauseWhenScrolledAway(playback)
            .mediaKeyboard(playback),
    ) {
        MediaTitleLine(
            title = attachment.displayName ?: stringResource(Res.string.media_audio),
            source = source,
            leading = { LettaIcon(LettaIcons.AudioLines, contentDescription = null) },
        )
        MediaTransportBar(playback, state, Modifier.fillMaxWidth())
        MediaStatusLine(state, unavailable)
    }
}
