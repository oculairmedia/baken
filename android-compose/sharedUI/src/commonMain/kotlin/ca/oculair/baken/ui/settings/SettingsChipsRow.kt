package ca.oculair.baken.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.settings.SettingsChip
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.ui.components.foundation.LettaChip
import ca.oculair.baken.ui.components.foundation.LettaClickTarget
import ca.oculair.baken.ui.theme.LettaDimens

/**
 * What a section's chips open: the host's opener for a [SettingsChip.target] (the shell's members
 * view opens an agent by its id). Null (Settings) draws every chip plain.
 */
internal val LocalSettingsChipOpener = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** The test tag of a chips row's "+N more" chip. */
internal const val SETTINGS_CHIPS_MORE_SUFFIX = "-more"

/**
 * A labelled set of chips: tonal chips that wrap to the row's width, the first [SettingsRow.Chips.visible]
 * shown and the rest behind a "+N more" chip, which shows them in place.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsChipsRow(row: SettingsRow.Chips) {
    val opener = LocalSettingsChipOpener.current
    var expanded by rememberSaveable(row.key) { mutableStateOf(false) }
    val shown = if (expanded) row.chips else row.chips.take(row.visible)
    Column(
        Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs).testTag(SettingsSectionTags.ROW_PREFIX + row.key),
    ) {
        Text(row.title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = LettaDimens.Space.xs),
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        ) {
            shown.forEach { chip -> SettingsChipItem(chip, opener) }
            if (!expanded && row.folded > 0) {
                LettaChip(
                    text = "+${row.folded} more",
                    onClick = { expanded = true },
                    modifier = Modifier.testTag(SettingsSectionTags.ROW_PREFIX + row.key + SETTINGS_CHIPS_MORE_SUFFIX),
                    target = LettaClickTarget.Inline,
                )
            }
        }
    }
}

@Composable
private fun SettingsChipItem(chip: SettingsChip, opener: ((String) -> Unit)?) {
    val target = chip.target
    LettaChip(
        text = chip.label,
        onClick = if (opener != null && target != null) ({ opener(target) }) else null,
        modifier = Modifier.testTag(SettingsSectionTags.OPTION_PREFIX + chip.key),
        target = LettaClickTarget.Inline,
    )
}
