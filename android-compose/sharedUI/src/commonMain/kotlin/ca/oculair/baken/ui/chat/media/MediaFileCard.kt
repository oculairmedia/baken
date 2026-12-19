package ca.oculair.baken.ui.chat.media

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.media.MediaPlaybackState
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.media_file
import ca.oculair.baken.ui.components.foundation.LettaIcon
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.tokens.LettaSpaceTokens
import org.jetbrains.compose.resources.stringResource

/** Any other file the agent links: its name and type, and the shared open-elsewhere action. */
@Composable
internal fun MediaFileCard(attachment: UiMediaAttachment, shape: Shape, modifier: Modifier = Modifier) {
    val source = attachment.playbackSource()
    MediaFrame(shape = shape, modifier = modifier.testTag(MediaTestTags.FILE_CARD)) {
        MediaTitleLine(
            title = attachment.displayName ?: stringResource(Res.string.media_file),
            source = source,
            leading = { LettaIcon(LettaIcons.File, contentDescription = null) },
        )
        Text(
            text = attachment.mediaType,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = LettaSpaceTokens.xs),
        )
        MediaStatusLine(state = MediaPlaybackState(), unavailable = unavailableReason(source))
    }
}
