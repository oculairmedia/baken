package ca.oculair.baken.data.shell.layout.edit

import ca.oculair.baken.data.shell.layout.ShellViews

internal fun appReplacementPrefix(changes: List<ShellLayoutLaneChange>): String {
    val removed = changes.flatMap { it.before - it.after.toSet() }.firstOrNull { it.view == ShellViews.APP }
    val added = changes.flatMap { it.after - it.before.toSet() }.firstOrNull { it.view == ShellViews.APP }
    return if (removed != null && added != null && removed != added) "Replaced app; " else ""
}
