package ca.oculair.baken.ui.shell.sidebar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.shell_execution_hide
import ca.oculair.baken.sharedui.resources.shell_execution_show
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import org.jetbrains.compose.resources.stringResource

/**
 * The person's way to show or hide one side view of the shell.
 * @property shown The layout shows the view now; the toggle then hides it.
 * @property toggle Shows the view when hidden, hides it when shown.
 */
@Immutable
class SideViewToggle(val shown: Boolean, val toggle: () -> Unit)

/**
 * The toggle of the "where this agent runs" view the workspace provides to its menus: null while the host runs no core
 * node (or no agent is open), so the menus offer nothing that would only say it is unavailable.
 */
val LocalExecutionToggle = compositionLocalOf<SideViewToggle?> { null }

/**
 * Where the open agent runs, drawn under its name in the agent panel (the workspace's replication chip,
 * replication-v1 R-10); null draws nothing.
 */
val LocalAgentPlacementBadge = compositionLocalOf<(@Composable () -> Unit)?> { null }

/** Shows or hides where the open agent runs, beside its chat; null while the host cannot say where agents run. */
@Composable
internal fun executionMenuItem(): LettaMenuItem? {
    val toggle = LocalExecutionToggle.current ?: return null
    val label = stringResource(if (toggle.shown) Res.string.shell_execution_hide else Res.string.shell_execution_show)
    return LettaMenuItem(label = label, onClick = toggle.toggle)
}
