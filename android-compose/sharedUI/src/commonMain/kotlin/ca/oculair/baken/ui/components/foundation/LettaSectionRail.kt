package ca.oculair.baken.ui.components.foundation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import ca.oculair.baken.ui.scroll.verticalScroll
import ca.oculair.baken.ui.theme.tokens.LettaControlTokens
import ca.oculair.baken.ui.theme.tokens.LettaSpaceTokens
import ca.oculair.baken.ui.theme.tokens.LettaTextAccents
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles

/** Vertical page navigation. Keep every destination reachable in short windows or at large type sizes. */
@Composable
internal fun LettaSectionRail(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(LettaSpaceTokens.hair),
    ) { content() }
}

/** Presentation of a section, independent of the screen's navigation state. */
@Immutable
internal data class LettaSectionLabel(
    val text: String,
    val icon: ImageVector? = null,
    val destructive: Boolean = false,
)

/** A destination in [LettaSectionRail]. Clip before selectable so all indications share the selection outline. */
@Composable
internal fun LettaSectionTab(
    label: LettaSectionLabel,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        label.destructive -> colors.error
        selected -> colors.onSecondaryContainer
        else -> colors.onSurfaceVariant
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = LettaControlTokens.minTouchTarget)
            .clip(MaterialTheme.shapes.medium)
            .background(if (selected) colors.secondaryContainer else Color.Transparent)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = LettaSpaceTokens.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaSpaceTokens.md),
    ) {
        label.icon?.let { LettaIcon(it, contentDescription = null, style = LettaIconStyle(tint = tint)) }
        Text(
            text = label.text,
            style = if (selected) LettaTextStyles.labelSemibold else LettaTextAccents.labelLargeRegular,
            color = tint,
        )
    }
}
