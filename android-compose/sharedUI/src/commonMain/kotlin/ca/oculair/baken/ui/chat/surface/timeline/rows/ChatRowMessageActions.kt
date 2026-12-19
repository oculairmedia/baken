package ca.oculair.baken.ui.chat.surface.timeline.rows

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.rows_fork_from_here
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.LettaDimens
import org.jetbrains.compose.resources.stringResource

/**
 * The hover "Fork from here" beside a reply's Copy. Hidden, it keeps its place
 * (no layout jump) and takes no clicks, as [CopyIconButton] does.
 */
@Composable
internal fun ForkIconButton(visible: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = visible,
        modifier = Modifier
            .size(LettaDimens.Control.actionButton)
            .alpha(if (visible) 1f else 0f)
            .clip(CircleShape)
            .testTag(ChatRowTestTags.FORK_REPLY),
    ) {
        Icon(
            LettaIcons.ForkRight,
            contentDescription = stringResource(Res.string.rows_fork_from_here),
            modifier = Modifier.size(LettaDimens.Control.icon),
        )
    }
}
