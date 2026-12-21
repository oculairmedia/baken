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
import ca.oculair.baken.sharedui.resources.shell_replication_this_device
import ca.oculair.baken.ui.chat.placement.ChatExecution
import ca.oculair.baken.ui.chat.placement.ChatMoves
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import ca.oculair.baken.ui.shell.placement.tone
import ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource
import ca.oculair.baken.ui.shell.placement.LocalShellAgentReplication
import ca.oculair.baken.ui.shell.placement.ShellAgentReplication
import ca.oculair.baken.ui.shell.placement.ShellReplicationChip
import ca.oculair.baken.ui.shell.placement.confirmedHostName
import ca.oculair.baken.ui.shell.sidebar.LocalAgentPlacementBadge
import ca.oculair.baken.ui.shell.sidebar.LocalExecutionToggle
import org.jetbrains.compose.resources.stringResource

/**
 * Binds the open [agent]'s indicator from the host's [LocalAgentReplicationSource] for [content]: one core subscription
 * while the agent is in view, closed when it changes or leaves. Tapping the agent panel chip shows the members view
 * beside the page in [members]' layout; the chat bar’s Run on action opens the "Run [agent] on" picker via
 * [LocalExecutionToggle].
 */
@Composable
internal fun ProvideShellReplication(agent: AgentId?, members: MembersWayIn, content: @Composable () -> Unit) {
    val source = LocalAgentReplicationSource.current
    val thisDevice = stringResource(Res.string.shell_replication_this_device)
    val snapshot by produceState(initialValue = ReplicationSnapshot(null, null), source, agent, thisDevice) {
        value = ReplicationSnapshot(null, null)
        if (source != null && agent != null) {
            source.of(agent).collect { next ->
                value = ReplicationSnapshot(next, confirmedHostName(next, value.confirmedHost, thisDevice))
            }
        }
    }
    val full = stringResource(Res.string.shell_replication_side_lane_full, sideLaneSlots())
    val tell = rememberSideViewRefusalNotice(full, stringResource(Res.string.shell_replication_not_shown), REFUSAL_KEY)
    val openMembers = remember(members, tell) {
        members.layout()?.let { layout ->
            { if (!MembersPlacement.shown(layout.config.value)) toggleSideView(layout, MembersPlacement)?.let(tell) }
        }
    }
    val executionToggle = LocalExecutionToggle.current
    val openExecution = remember(executionToggle) {
        executionToggle?.let { toggle -> { if (!toggle.shown) toggle.toggle() } }
    }
    val provided = remember(snapshot, openMembers) {
        snapshot.replication?.let { ShellAgentReplication(it, openMembers) }
    }
    val badge = remember(provided) { provided?.let { shown -> @Composable { ShellReplicationChip(shown) } } }
    val moves = remember(agent, source) { ChatMoves() }
    val execution = remember(snapshot, openExecution, moves) {
        ChatExecution(snapshot.confirmedHost, snapshot.replication?.indicator?.tone(), openExecution, moves)
    }
    CompositionLocalProvider(
        LocalShellAgentReplication provides provided,
        LocalAgentPlacementBadge provides badge,
        LocalChatExecution provides execution,
        content = content,
    )
}

private data class ReplicationSnapshot(val replication: AgentReplication?, val confirmedHost: String?)

/**
 * Where tapping the indicator can open the members view: the workspace's layout [store], in a window that is not
 * [compact] (a compact window never draws the members view over the page) and whose host [hasMembers] (else the view
 * would only say it is unavailable). Otherwise the chip shows its state with no tap.
 */
internal data class MembersWayIn(val store: ShellLayoutConfigStore?, val compact: Boolean, val hasMembers: Boolean) {
    fun layout(): ShellLayoutConfigStore? = store?.takeIf { hasMembers && !compact }
}

private const val REFUSAL_KEY = "shell-replication-refused"
