package ca.oculair.baken.ui.shell.sidebar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf

/**
 * The person's way to show or hide one side view of the shell.
 * @property shown The layout shows the view now; the toggle then hides it.
 * @property toggle Shows the view when hidden, hides it when shown.
 */
@Immutable
internal class SideViewToggle(val shown: Boolean, val toggle: () -> Unit)

/**
 * The toggle of the "where this agent runs" view the workspace provides to the composer: null while the host runs no core
 * node (or no agent is open), so the composer offers nothing that would only say it is unavailable.
 */
internal val LocalExecutionToggle = compositionLocalOf<SideViewToggle?> { null }

/**
 * Where the open agent runs, drawn under its name in the agent panel (the workspace's replication chip,
 * replication-v1 R-10); null draws nothing.
 */
internal val LocalAgentPlacementBadge = compositionLocalOf<(@Composable () -> Unit)?> { null }
