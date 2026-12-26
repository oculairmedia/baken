package ca.oculair.baken.ui.components.foundation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.ui.theme.tokens.LettaControlTokens
import ca.oculair.baken.ui.theme.tokens.LettaSpaceTokens

/**
 * The inline switch: a short [label] then the switch, as wide as its words, for a toolbar or a
 * navigator row ("All agents"). [LettaToggleRow] is its full-width list-row sibling.
 *
 * The label and the switch are one hit target (one node, role Switch) at least the platform's
 * minimum touch target tall. A disabled [label] greys both and ignores taps. [modifier] goes on the
 * whole control (test tags).
 */
@Composable
internal fun LettaSwitch(
    label: LettaRowLabel,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = if (label.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier
            .heightIn(min = LettaControlTokens.minTouchTarget)
            .toggleable(value = checked, enabled = label.enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaSpaceTokens.sm),
    ) {
        Text(label.title, style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1)
        Switch(checked = checked, onCheckedChange = null, enabled = label.enabled)
    }
}
