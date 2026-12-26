package ca.oculair.baken.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.search.MessageSearchCapabilities
import ca.oculair.baken.data.search.MessageSearchSelection
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.components.foundation.LettaChipTab
import ca.oculair.baken.ui.components.foundation.LettaChipTabRow
import androidx.compose.ui.semantics.Role

/** Test tags for the shared search's mode and role chips. */
private object LettaSearchChipTags {
    fun chip(id: String): String = "letta-search-chip-$id"
}

/** Mode chips when the host supports more than one; role chips whenever the host searches messages. */
internal fun messageSearchChipRows(
    capabilities: MessageSearchCapabilities,
    selection: MessageSearchSelection,
    onChange: (MessageSearchSelection) -> Unit,
): List<LettaSearchChipRow> = buildList {
    if (capabilities.showsModes()) {
        add(modeChipRow(capabilities, selection, onChange))
    }
    if (capabilities.roles.isNotEmpty()) {
        add(roleChipRow(capabilities, selection, onChange))
    }
}

@Composable
internal fun LettaSearchChipRows(rows: List<LettaSearchChipRow>, modifier: Modifier = Modifier) {
    if (rows.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = LettaDimens.Space.sm),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.hair),
    ) {
        rows.forEach { row -> ChipStrip(row) }
    }
}

@Composable
private fun ChipStrip(row: LettaSearchChipRow) {
    LettaChipTabRow(modifier = Modifier.fillMaxWidth()) {
        row.chips.forEach { chip ->
            LettaChipTab(
                text = chip.label,
                active = chip.selected,
                onClick = chip.onClick,
                modifier = Modifier.testTag(LettaSearchChipTags.chip(chip.id)),
                role = if (row.exclusive) Role.Tab else Role.Checkbox,
            )
        }
    }
}

private fun modeChipRow(
    capabilities: MessageSearchCapabilities,
    selection: MessageSearchSelection,
    onChange: (MessageSearchSelection) -> Unit,
): LettaSearchChipRow = LettaSearchChipRow(
    chips = capabilities.modes.map { mode ->
        LettaSearchChip(mode.wire, mode.label, selection.mode == mode) {
            onChange(selection.copy(mode = mode))
        }
    },
    exclusive = true,
)

private fun roleChipRow(
    capabilities: MessageSearchCapabilities,
    selection: MessageSearchSelection,
    onChange: (MessageSearchSelection) -> Unit,
): LettaSearchChipRow = LettaSearchChipRow(
    chips = capabilities.roles.map { role ->
        LettaSearchChip(role.id, role.label, role in selection.roles) {
            onChange(selection.toggled(role))
        }
    },
)
