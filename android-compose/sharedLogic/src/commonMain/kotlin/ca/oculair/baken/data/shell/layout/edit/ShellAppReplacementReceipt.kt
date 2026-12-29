package ca.oculair.baken.data.shell.layout.edit

import ca.oculair.baken.data.shell.layout.ShellViews
import ca.oculair.baken.data.shell.layout.ModuleSlot

internal fun appReplacementPrefix(changes: List<ShellLayoutLaneChange>): String {
    val removed = changes.flatMap { it.before - it.after.toSet() }.firstOrNull { it.view == ShellViews.APP }
    val added = changes.flatMap { it.after - it.before.toSet() }.firstOrNull { it.view == ShellViews.APP }
    val swapped = listOfNotNull(removed, added).distinct()
    return if (swapped.size == 2) "Replaced app; " else ""
}

internal fun laneSummary(change: ShellLayoutLaneChange): String {
    val label = ShellLayoutCatalog.lane(change.lane)?.label ?: change.lane
    val removed = change.before - change.after.toSet()
    val added = change.after - change.before.toSet()
    val kept = change.before.filter { it in change.after }
    val parts = listOfNotNull(
        added.takeIf { it.isNotEmpty() }?.let { "added ${names(change.lane, it)}" },
        removed.takeIf { it.isNotEmpty() }?.let { "removed ${names(change.lane, it)}" },
        "reordered".takeIf { kept != change.after.filter { it in change.before } },
    )
    return "$label: ${parts.joinToString(", ")}"
}

private fun names(lane: String, slots: List<ModuleSlot>): String = slots.joinToString { slot ->
    val label = ShellLayoutCatalog.label(lane, slot)
    slot.objectRef?.let { "$label $it" } ?: label
}

