package ca.oculair.baken.ui.shell.sideview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutCatalog
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutEditResult
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutEditRule
import ca.oculair.baken.data.shell.layout.edit.SideViewPlacement
import ca.oculair.baken.ui.host.LocalOverlayHost
import ca.oculair.baken.ui.host.Overlay
import ca.oculair.baken.ui.shell.sidebar.SideViewToggle

/** Why the person's toggle of a side view (shared notes, where an agent runs) left the layout as it was. */
internal enum class SideViewRefusal {
    /** The side lane already holds as many views as it may; the person must close one first. */
    SIDE_LANE_FULL,

    /** Any other refusal, or the layout changed under the toggle. */
    NOT_APPLIED,
}

/** Shows or hides [placement]'s view in [store]'s layout; why not when the edit is refused or stale, else null. */
internal fun toggleSideView(store: ShellLayoutConfigStore, placement: SideViewPlacement, compact: Boolean = false): SideViewRefusal? {
    val before = store.config.value
    return when (val result = placement.toggled(before, compact)) {
        is ShellLayoutEditResult.Applied -> SideViewRefusal.NOT_APPLIED.takeIf { store.commit(result.after, expected = before) == null }
        is ShellLayoutEditResult.Rejected -> refusal(result)
    }
}

private fun refusal(rejected: ShellLayoutEditResult.Rejected): SideViewRefusal {
    val full = rejected.errors.any { it.rule == ShellLayoutEditRule.LANE_FULL }
    return if (full) SideViewRefusal.SIDE_LANE_FULL else SideViewRefusal.NOT_APPLIED
}

/**
 * Tells the person, in the window's notice line, why a toggle did nothing: [full] when the side lane has no room (the
 * lane's size is [sideLaneSlots]), [notApplied] otherwise. [key] keeps one notice per view.
 */
@Composable
internal fun rememberSideViewRefusalNotice(full: String, notApplied: String, key: String): (SideViewRefusal) -> Unit {
    val overlays = LocalOverlayHost.current
    return remember(overlays, full, notApplied, key) {
        { refusal ->
            val message = if (refusal == SideViewRefusal.SIDE_LANE_FULL) full else notApplied
            overlays?.show(Overlay.Snackbar(message, key = key))
        }
    }
}

/** The number of views the side lane holds at most, for the "no room" notice. */
internal fun sideLaneSlots(): Int = ShellLayoutCatalog.lane(ShellLanes.SIDE)?.maxSlots ?: 0

/**
 * The person's toggle of [placement]'s view over this workspace's own layout [store]; null while there is no store. The
 * person's own toggle is kept in the layout history but raises no "layout changed" notice. A toggle the layout rules
 * refuse tells the person why through [tell]. In a [compact] window the toggle reads and acts on the view the person
 * sees, not one another side view covers.
 */
@Composable
internal fun rememberSideViewToggle(
    store: ShellLayoutConfigStore?,
    placement: SideViewPlacement,
    compact: Boolean,
    tell: (SideViewRefusal) -> Unit,
): SideViewToggle? {
    val layout = store?.config?.collectAsState()?.value
    return remember(store, layout, placement, compact, tell) {
        val shown = layout?.let { placement.shownFor(it, compact) } == true
        store?.let { SideViewToggle(shown) { toggleSideView(it, placement, compact)?.let(tell) } }
    }
}
