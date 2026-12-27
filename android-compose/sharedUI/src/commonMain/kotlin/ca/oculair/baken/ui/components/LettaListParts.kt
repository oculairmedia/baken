package ca.oculair.baken.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.customColors

/**
 * The quiet one-liner an empty section shows ("No chats"). For a whole page or pane with nothing to
 * show, use [ca.oculair.baken.ui.components.foundation.LettaEmptyState].
 */
@Composable
internal fun LettaEmptyHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = LettaDimens.Space.xs, top = LettaDimens.Space.hair),
    )
}

/**
 * The shared caption: one muted small line (the zone times read in, a stretch of empty days in an
 * agenda). [LettaPageHeader] draws its caption with it.
 */
@Composable
internal fun LettaCaption(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.customColors.onSurfaceMutedColor,
        modifier = modifier,
    )
}
