package ca.oculair.baken.ui.shell.sideview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.edit.MembersPlacement
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.shell_replication_not_shown
import ca.oculair.baken.sharedui.resources.shell_replication_side_lane_full
import ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource
import ca.oculair.baken.ui.shell.placement.LocalShellAgentReplication
import ca.oculair.baken.ui.shell.placement.ShellAgentReplication
import ca.oculair.baken.ui.shell.placement.ShellReplicationChip
import ca.oculair.baken.ui.shell.sidebar.LocalAgentPlacementBadge
import org.jetbrains.compose.resources.stringResource

/**
 * Binds the open [agent]'s indicator from the host's [LocalAgentReplicationSource] for [content]: one core subscription
 * while the agent is in view, closed when it changes or leaves. Tapping shows the members view beside the page in
 * [members]' layout, never hiding it (the view's own close does that).
 */
@Composable
internal fun ProvideShellReplication(agent: AgentId?, members: MembersWayIn, content: @Composable () -> Unit) {
    val source = LocalAgentReplicationSource.current
    val replication by produceState<AgentReplication?>(initialValue = null, source, agent) {
        value = null
        if (source != null && agent != null) source.of(agent).collect { value = it }
    }
    val full = stringResource(Res.string.shell_replication_side_lane_full, sideLaneSlots())
    val tell = rememberSideViewRefusalNotice(full, stringResource(Res.string.shell_replication_not_shown), REFUSAL_KEY)
    val open = remember(members, tell) {
        members.layout()?.let { layout ->
            { if (!MembersPlacement.shown(layout.config.value)) toggleSideView(layout, MembersPlacement)?.let(tell) }
        }
    }
    val provided = remember(replication, open) { replication?.let { ShellAgentReplication(it, open) } }
    val badge = remember(provided) { provided?.let { shown -> @Composable { ShellReplicationChip(shown) } } }
    CompositionLocalProvider(LocalShellAgentReplication provides provided, LocalAgentPlacementBadge provides badge, content = content)
}

/**
 * Where tapping the indicator can open the members view: the workspace's layout [store], in a window that is not
 * [compact] (a compact window never draws the members view over the page) and whose host [hasMembers] (else the view
 * would only say it is unavailable). Otherwise the chip shows its state with no tap.
 */
internal data class MembersWayIn(val store: ShellLayoutConfigStore?, val compact: Boolean, val hasMembers: Boolean) {
    fun layout(): ShellLayoutConfigStore? = store?.takeIf { hasMembers && !compact }
}

private const val REFUSAL_KEY = "shell-replication-refused"
