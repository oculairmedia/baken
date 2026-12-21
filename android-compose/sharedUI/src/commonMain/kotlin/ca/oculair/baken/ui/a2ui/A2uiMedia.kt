package ca.oculair.baken.ui.a2ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.a2ui.A2uiComponent
import ca.oculair.baken.ui.components.foundation.LettaPanel
import ca.oculair.baken.ui.components.foundation.LettaSlider
import ca.oculair.baken.ui.theme.LettaDimens

@Composable
internal fun A2uiRenderContext.A2uiMedia(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
    kind: A2uiMediaKind,
) {
    val source = resolveBindingText(
        component.raw["url"] ?: component.raw["src"] ?: component.raw["source"],
        surface,
        renderScope,
    )?.takeIf { it.isNotBlank() }

    if (source == null) {
        A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
        return
    }

    var playing by remember(component.id, source) { mutableStateOf(false) }
    val title = resolveBindingText(component.raw["title"] ?: component.raw["label"], surface, renderScope)
        ?: if (kind == A2uiMediaKind.Video) "Video" else "Audio"

    LettaPanel(modifier = modifier.fillMaxWidth().testTag(kind.testTag)) {
        Column(
            modifier = Modifier.padding(LettaDimens.Space.md),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            MediaHeading(kind, title, playing)
            PlaybackControls(playing) { playing = !playing }
            Text(
                text = source,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MediaHeading(kind: A2uiMediaKind, title: String, playing: Boolean) {
    if (kind == A2uiMediaKind.Video) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (playing) "Playing" else "Paused",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun PlaybackControls(playing: Boolean, toggle: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            onClick = toggle,
            modifier = Modifier.testTag(A2uiTestTags.MEDIA_PLAY_PAUSE),
        ) {
            Text(if (playing) "Pause" else "Play")
        }
        LettaSlider(
            value = if (playing) 0.12f else 0f,
            onValueChange = {},
            enabled = false,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "0:00",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
