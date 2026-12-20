package ca.oculair.baken.ui.shell.placement

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.node.placement.AgentReplicationSource
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.shell_replication_behind
import ca.oculair.baken.sharedui.resources.shell_replication_caught_up
import ca.oculair.baken.sharedui.resources.shell_replication_held_here
import ca.oculair.baken.sharedui.resources.shell_replication_remote_holder
import ca.oculair.baken.sharedui.resources.shell_replication_holder_offline
import ca.oculair.baken.sharedui.resources.shell_replication_holder_offline_just_now
import ca.oculair.baken.sharedui.resources.shell_replication_moving
import ca.oculair.baken.sharedui.resources.shell_replication_no_holder
import ca.oculair.baken.sharedui.resources.shell_replication_open_execution
import ca.oculair.baken.sharedui.resources.shell_replication_open_members
import ca.oculair.baken.ui.components.foundation.LettaChip
import ca.oculair.baken.ui.components.foundation.LettaChipSlots
import ca.oculair.baken.ui.components.foundation.LettaClickTarget
import ca.oculair.baken.ui.components.foundation.LettaIcon
import ca.oculair.baken.ui.components.foundation.LettaIconStyle
import ca.oculair.baken.ui.components.foundation.LettaStatusDot
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.tokens.LettaControlTokens
import ca.oculair.baken.ui.theme.tokens.LettaStatusTone
import ca.oculair.baken.util.time.TimeLabels
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import org.jetbrains.compose.resources.stringResource

/**
 * Where a host reads the replication indicator (replication-v1 R-10). Null (the default) is a host without a core node
 * (the browser): it binds no source and the shell shows no indicator.
 */
val LocalAgentReplicationSource = staticCompositionLocalOf<AgentReplicationSource?> { null }

/**
 * The indicator of the agent in view and its actions, as the workspace provides them: null while there is nothing to
 * show. [openMembers] opens the devices view from the agent panel chip (null on compact windows or without a members
 * view). [confirmedHostName] is the last confirmed holder name (held across in-flight moves until confirmed), and
 * [openExecution] opens the "Run [agent] on" picker from the header chip.
 */
@Immutable
class ShellAgentReplication(
    val replication: AgentReplication,
    val openMembers: (() -> Unit)?,
    val confirmedHostName: String? = null,
    val openExecution: (() -> Unit)? = null,
)

/** The indicator the agent panel and the chat header draw ([ShellReplicationChip], [ShellHeaderHostChip]); null shows nothing. */
val LocalShellAgentReplication = compositionLocalOf<ShellAgentReplication?> { null }

/** Test tags of the indicator. */
object ShellReplicationTags {
    /** The replication status chip in the agent panel. */
    const val CHIP = "shell-replication-chip"

    /** The confirmed-host chip in the workspace header. */
    const val HEADER_CHIP = "shell-header-host-chip"
}

/**
 * The quiet tonal chip naming where the open agent runs and whether this device's copy is current (replication-v1
 * R-10): a status dot and words on the shared chip surface, no outline. Draws the workspace's indicator
 * ([LocalShellAgentReplication]) and nothing while there is none.
 */
@Composable
fun ShellReplicationChip(modifier: Modifier = Modifier) {
    LocalShellAgentReplication.current?.let { ShellReplicationChip(it, modifier) }
}

/** The chip for [shown]: a header hoisted out of the workspace (the desktop's title bar) carries it as state. */
@Composable
fun ShellReplicationChip(shown: ShellAgentReplication, modifier: Modifier = Modifier) {
    val label = replicationLabel(shown.replication)
    val open = shown.openMembers
    val action = stringResource(Res.string.shell_replication_open_members)
    LettaChip(
        text = label,
        onClick = open,
        modifier = modifier
            .testTag(ShellReplicationTags.CHIP)
            .semantics { contentDescription = if (open != null) "$label. $action" else label },
        slots = LettaChipSlots(leading = { LettaStatusDot(shown.replication.indicator.tone()) }),
        target = LettaClickTarget.Inline,
    )
}

/**
 * The header chip naming the agent's confirmed host with a device icon: tapping opens the "Run [agent] on" picker.
 * Shows nothing until a host is confirmed; while a move is in flight, keeps the previously confirmed host name.
 */
@Composable
fun ShellHeaderHostChip(shown: ShellAgentReplication, modifier: Modifier = Modifier) {
    val host = shown.confirmedHostName ?: return
    val open = shown.openExecution
    val action = stringResource(Res.string.shell_replication_open_execution)
    LettaChip(
        text = host,
        onClick = open,
        modifier = modifier
            .testTag(ShellReplicationTags.HEADER_CHIP)
            .semantics { contentDescription = if (open != null) "$host. $action" else host },
        slots = HEADER_DEVICE_SLOT,
        target = LettaClickTarget.Inline,
    )
}

private val HEADER_DEVICE_SLOT = LettaChipSlots(
    leading = { LettaIcon(LettaIcons.Server, contentDescription = null, style = LettaIconStyle(LettaControlTokens.iconSm)) },
)

/**
 * Resolves the host name shown in the header chip: updates only on a confirmed placement state, holding
 * [previousConfirmed] while a move is in flight (`Moving`), and clearing on `null` / `NoHolder`.
 */
internal fun confirmedHostName(
    current: AgentReplication?,
    previousConfirmed: String?,
    thisDeviceLabel: String,
): String? = when (current?.indicator) {
    null, ReplicationIndicator.NoHolder -> null
    ReplicationIndicator.Moving -> previousConfirmed
    ReplicationIndicator.HeldHere -> current.holderName?.takeIf(String::isNotBlank) ?: thisDeviceLabel
    ReplicationIndicator.RemoteHolder,
    ReplicationIndicator.CaughtUp,
    is ReplicationIndicator.Behind,
    is ReplicationIndicator.HolderOffline,
    -> current.holderName?.takeIf(String::isNotBlank)
}

/** What the chip says for [replication]. */
@Composable
internal fun replicationLabel(replication: AgentReplication): String {
    val holder = replication.holderName.orEmpty()
    return when (val indicator = replication.indicator) {
        ReplicationIndicator.CaughtUp -> stringResource(Res.string.shell_replication_caught_up, holder)
        is ReplicationIndicator.Behind -> stringResource(Res.string.shell_replication_behind, holder, indicator.entries)
        is ReplicationIndicator.HolderOffline -> offlineLabel(holder, indicator.lastSeen)
        ReplicationIndicator.RemoteHolder -> stringResource(Res.string.shell_replication_remote_holder, holder)
        ReplicationIndicator.HeldHere -> stringResource(Res.string.shell_replication_held_here)
        ReplicationIndicator.Moving -> stringResource(Res.string.shell_replication_moving, holder)
        ReplicationIndicator.NoHolder -> stringResource(Res.string.shell_replication_no_holder)
    }
}

/** An offline holder with when it was last seen, worded as the members view words it (presence-v1 PR-10). */
@Composable
private fun offlineLabel(holder: String, lastSeen: Instant): String {
    val now = Clock.System.now()
    return if (now - lastSeen < 1.minutes) {
        stringResource(Res.string.shell_replication_holder_offline_just_now, holder)
    } else {
        stringResource(Res.string.shell_replication_holder_offline, holder, TimeLabels.age(lastSeen, now))
    }
}

/** The dot's tone: calm when current or here, a warning while behind or moving, idle when nobody can serve it. */
internal fun ReplicationIndicator.tone(): LettaStatusTone = when (this) {
    ReplicationIndicator.CaughtUp, ReplicationIndicator.RemoteHolder, ReplicationIndicator.HeldHere -> LettaStatusTone.Success
    is ReplicationIndicator.Behind, ReplicationIndicator.Moving -> LettaStatusTone.Warning
    is ReplicationIndicator.HolderOffline, ReplicationIndicator.NoHolder -> LettaStatusTone.Idle
}
