package ca.oculair.baken.ui.chat.surface.status

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.runtime.CommandActivity
import ca.oculair.baken.data.runtime.CommandState
import ca.oculair.baken.data.runtime.LiveCompaction
import ca.oculair.baken.data.runtime.LiveNotice
import ca.oculair.baken.data.runtime.LiveRetry
import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.runtime.NoticeLevel
import ca.oculair.baken.data.runtime.RuntimeLiveStatus
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.run_status_approval
import ca.oculair.baken.sharedui.resources.run_status_command
import ca.oculair.baken.sharedui.resources.run_status_command_dismiss
import ca.oculair.baken.sharedui.resources.run_status_command_failed
import ca.oculair.baken.sharedui.resources.run_status_command_running
import ca.oculair.baken.sharedui.resources.run_status_command_succeeded
import ca.oculair.baken.sharedui.resources.run_status_compacted
import ca.oculair.baken.sharedui.resources.run_status_compacted_counts
import ca.oculair.baken.sharedui.resources.run_status_compacting
import ca.oculair.baken.sharedui.resources.run_status_hint_approval
import ca.oculair.baken.sharedui.resources.run_status_hint_command
import ca.oculair.baken.sharedui.resources.run_status_hint_tool
import ca.oculair.baken.sharedui.resources.run_status_hint_unreported
import ca.oculair.baken.sharedui.resources.run_status_hint_waiting
import ca.oculair.baken.sharedui.resources.run_status_latest_phase
import ca.oculair.baken.sharedui.resources.run_status_processing
import ca.oculair.baken.sharedui.resources.run_status_retry_in
import ca.oculair.baken.sharedui.resources.run_status_retry_now
import ca.oculair.baken.sharedui.resources.run_status_retry_provider
import ca.oculair.baken.sharedui.resources.run_status_retrying
import ca.oculair.baken.sharedui.resources.run_status_sending
import ca.oculair.baken.sharedui.resources.run_status_tool
import ca.oculair.baken.sharedui.resources.run_status_unavailable
import ca.oculair.baken.sharedui.resources.run_status_waiting
import ca.oculair.baken.sharedui.resources.run_status_working
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.components.foundation.LettaSpinner
import ca.oculair.baken.ui.components.row.LocalLettaRowTooltip
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock

/** Test tags of the live status line. */
internal object RunStatusTestTags {
    const val LINE = "run-status-line"
    const val PHASE = "run-status-phase"
    const val HINT = "run-status-hint"
    const val SPINNER = "run-status-spinner"
    const val NOTICE = "run-status-notice"
    const val COMMAND = "run-status-command"
    const val COMMAND_OUTPUT = "run-status-command-output"
    const val COMMAND_DISMISS = "run-status-command-dismiss"
    const val COMPACTION = "run-status-compaction"
}

/** Whose status the line tells; what it remembers about one conversation's turn does not carry over to another. */
internal val LocalRunStatusConversation = staticCompositionLocalOf<String?> { null }

/**
 * One line above the composer naming the latest phase the server reported ("Waiting for the model…",
 * "Retrying (2/5) in 4 s"), with what to expect while it lasts ("There may be no new messages while it
 * generates."), the server's latest status message, and a card per server-side command (running, then its
 * output until dismissed). The line is a report, not a progress indicator, and its spinner says so.
 *
 * When [companionShowing] (the composer companion already says "Thinking…" with the elapsed time and
 * running tool) the plain phase label is dropped as a duplicate; the expectation hint, retry countdown,
 * notices and command cards, which the companion does not carry, stay.
 *
 * Draws nothing when [status] has nothing to say, so it costs no space between turns.
 */
@Composable
internal fun RunStatusLine(
    status: RuntimeLiveStatus,
    modifier: Modifier = Modifier,
    companionShowing: Boolean = false,
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    var dismissed by remember { mutableStateOf(emptySet<String>()) }
    val commands = status.commands.filter { it.running || it.commandId !in dismissed }
    // The companion and the runtime status clear independently, and the phase may still move on in between.
    // Until the loop is idle again the companion has spoken for the turn, so the line does not flash up in that gap.
    var covered by remember(status.phase == null, LocalRunStatusConversation.current) { mutableStateOf(false) }
    if (companionShowing) SideEffect { covered = true }
    val spokenFor = companionShowing || (covered && status.phase !in SaidWithoutCompanion)
    val phase = phaseLabel(status).takeUnless { spokenFor && it is PhaseLabel.Fixed }
    val hint = rememberDueHint(status)
    if (nothingToShow(phase, hint, status, commands)) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.xs)
            .testTag(RunStatusTestTags.LINE),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        commands.forEach { command ->
            CommandCard(command, onDismiss = { dismissed = dismissed + command.commandId })
        }
        StatusDetails(status, phase, hint, now)
    }
}

/** The compaction, phase, hint and notice lines, in that order; each only when it has something to say. */
@Composable
private fun StatusDetails(status: RuntimeLiveStatus, phase: PhaseLabel?, hint: StringResource?, now: () -> Long) {
    status.compaction?.let { CompactionRow(it) }
    if (phase != null) PhaseRow(phase, now)
    hint?.let { PhaseHint(it) }
    status.notice?.let { NoticeText(it) }
}

/**
 * [phaseHint] once its phase has gone on long enough for the quiet it explains to be noticed. Most waits are over within a
 * fraction of a second, and a hint for those would only push the messages up and back. An approval waits on the person,
 * so its hint is there at once.
 */
@Composable
private fun rememberDueHint(status: RuntimeLiveStatus): StringResource? {
    val hint = phaseHint(status)
    val atOnce = status.phase == LoopPhase.WaitingOnApproval
    var due by remember(hint) { mutableStateOf(atOnce) }
    LaunchedEffect(hint) {
        if (hint != null && !atOnce) {
            delay(HINT_AFTER_MILLIS)
            due = true
        }
    }
    return hint.takeIf { due }
}

private fun nothingToShow(
    phase: PhaseLabel?,
    hint: StringResource?,
    status: RuntimeLiveStatus,
    commands: List<CommandActivity>,
): Boolean = phase == null && hint == null && commands.isEmpty() && status.hasNoDetail()

private fun RuntimeLiveStatus.hasNoDetail(): Boolean = notice == null && compaction == null

/** What the phase row says, before any retry countdown is filled in; null when nothing runs. */
internal sealed interface PhaseLabel {
    data class Fixed(val text: StringResource) : PhaseLabel
    data object Unavailable : PhaseLabel

    data class Retry(val retry: LiveRetry) : PhaseLabel
}

internal fun phaseLabel(status: RuntimeLiveStatus): PhaseLabel? {
    status.retry?.let { return PhaseLabel.Retry(it) }
    return when (status.phase ?: return null) {
        LoopPhase.SendingRequest -> PhaseLabel.Fixed(Res.string.run_status_sending)
        LoopPhase.WaitingForResponse -> PhaseLabel.Fixed(Res.string.run_status_waiting)
        LoopPhase.Retrying -> PhaseLabel.Fixed(Res.string.run_status_retrying)
        LoopPhase.ProcessingResponse -> PhaseLabel.Fixed(Res.string.run_status_processing)
        LoopPhase.ExecutingClientTool -> PhaseLabel.Fixed(Res.string.run_status_tool)
        LoopPhase.ExecutingCommand -> PhaseLabel.Fixed(Res.string.run_status_command)
        LoopPhase.WaitingOnApproval -> PhaseLabel.Fixed(Res.string.run_status_approval)
        LoopPhase.WaitingOnInput -> null
        LoopPhase.Unknown -> PhaseLabel.Fixed(Res.string.run_status_working)
        LoopPhase.Indeterminate -> PhaseLabel.Unavailable
    }
}

/**
 * What the person should expect while the reported phase lasts ("There may be no new messages while it generates."),
 * for the phases where the transcript can go quiet or the run is paused on them; null for the brief ones and during a
 * retry, whose countdown already says what happens next. It stays even when the companion carries the phase label,
 * since the companion does not say it.
 */
internal fun phaseHint(status: RuntimeLiveStatus): StringResource? {
    if (status.retry != null) return null
    return when (status.phase) {
        LoopPhase.WaitingForResponse -> Res.string.run_status_hint_waiting
        LoopPhase.ExecutingClientTool -> Res.string.run_status_hint_tool
        LoopPhase.ExecutingCommand -> Res.string.run_status_hint_command
        LoopPhase.WaitingOnApproval -> Res.string.run_status_hint_approval
        LoopPhase.Unknown -> Res.string.run_status_hint_unreported
        else -> null
    }
}

/** Whole seconds until [retry] fires, rounded up, never negative. */
internal fun retrySecondsLeft(retry: LiveRetry, nowMs: Long): Int {
    val remaining = retry.retryAtEpochMs - nowMs
    if (remaining <= 0L) return 0
    return ((remaining + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
}

@Composable
private fun PhaseRow(phase: PhaseLabel, now: () -> Long) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        if (phase != PhaseLabel.Unavailable) LatestPhaseSpinner()
        Text(
            text = phaseText(phase, now),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(RunStatusTestTags.PHASE),
        )
    }
}

/**
 * The phase row's spinner, saying (to a screen reader, and on hover) that the row is the latest phase the server
 * reported rather than a live progress indicator: the spinner turns whether or not anything is happening.
 */
@Composable
private fun LatestPhaseSpinner() {
    val framing = stringResource(Res.string.run_status_latest_phase)
    // The host's hover label (none on touch hosts), so the status line stays free of host packages.
    LocalLettaRowTooltip.current(framing) {
        LettaSpinner(
            size = LettaDimens.Control.spinnerSm,
            modifier = Modifier
                .semantics { contentDescription = framing }
                .testTag(RunStatusTestTags.SPINNER),
        )
    }
}

/** The expectation line under the phase; two lines at most, quieter than the phase itself. */
@Composable
private fun PhaseHint(hint: StringResource) {
    Text(
        text = stringResource(hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = HINT_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag(RunStatusTestTags.HINT),
    )
}

@Composable
private fun phaseText(phase: PhaseLabel, now: () -> Long): String = when (phase) {
    is PhaseLabel.Fixed -> stringResource(phase.text)
    PhaseLabel.Unavailable -> stringResource(Res.string.run_status_unavailable)
    is PhaseLabel.Retry -> retryText(phase.retry, now)
}

@Composable
private fun retryText(retry: LiveRetry, now: () -> Long): String {
    val seconds by produceState(retrySecondsLeft(retry, now()), retry) {
        while (value > 0) {
            delay(COUNTDOWN_TICK_MS)
            value = retrySecondsLeft(retry, now())
        }
    }
    val counted = if (seconds > 0) {
        stringResource(Res.string.run_status_retry_in, retry.attempt, retry.maxAttempts, seconds)
    } else {
        stringResource(Res.string.run_status_retry_now, retry.attempt, retry.maxAttempts)
    }
    val provider = retry.provider?.takeIf { it.isNotBlank() } ?: return counted
    return counted + " " + stringResource(Res.string.run_status_retry_provider, provider)
}

/** "Compacting the conversation…", then what it came to. */
@Composable
private fun CompactionRow(compaction: LiveCompaction) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        modifier = Modifier.testTag(RunStatusTestTags.COMPACTION),
    ) {
        if (compaction.running) LettaSpinner(size = LettaDimens.Control.spinnerSm)
        Text(
            text = compactionText(compaction),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun compactionText(compaction: LiveCompaction): String {
    if (compaction.running) return stringResource(Res.string.run_status_compacting)
    val counts = compaction.messageCounts ?: return stringResource(Res.string.run_status_compacted)
    return stringResource(Res.string.run_status_compacted_counts, counts.first, counts.second)
}

@Composable
private fun NoticeText(notice: LiveNotice) {
    val color = when (notice.level) {
        NoticeLevel.Warning -> MaterialTheme.colorScheme.error
        NoticeLevel.Success -> MaterialTheme.colorScheme.primary
        NoticeLevel.Info -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = notice.message,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag(RunStatusTestTags.NOTICE),
    )
}

@Composable
private fun CommandCard(command: CommandActivity, onDismiss: () -> Unit) {
    val failed = command.state == CommandState.Failed
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().testTag(RunStatusTestTags.COMMAND),
    ) {
        Column(Modifier.padding(horizontal = LettaDimens.Space.md, vertical = LettaDimens.Space.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
                if (command.running) LettaSpinner(size = LettaDimens.Control.spinnerSm)
                Text(
                    text = stringResource(command.headline(), command.input.ifBlank { "command" }),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (!command.running) {
                    TextButton(onClick = onDismiss, modifier = Modifier.testTag(RunStatusTestTags.COMMAND_DISMISS)) {
                        Text(stringResource(Res.string.run_status_command_dismiss))
                    }
                }
            }
            command.output?.takeIf { it.isNotBlank() }?.let { CommandOutput(it, command) }
        }
    }
}

@Composable
private fun CommandOutput(output: String, command: CommandActivity) {
    SelectionContainer {
        Text(
            text = output,
            style = if (command.preformatted) LettaTextStyles.mono else MaterialTheme.typography.bodySmall,
            maxLines = OUTPUT_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .alpha(if (command.dimOutput) DIM_ALPHA else 1f)
                .testTag(RunStatusTestTags.COMMAND_OUTPUT),
        )
    }
}

private fun CommandActivity.headline(): StringResource = when (state) {
    CommandState.Running -> Res.string.run_status_command_running
    CommandState.Succeeded -> Res.string.run_status_command_succeeded
    CommandState.Failed -> Res.string.run_status_command_failed
}

private const val MILLIS_PER_SECOND = 1_000L
private const val COUNTDOWN_TICK_MS = 250L
private const val OUTPUT_MAX_LINES = 12
/** Phases the person has to hear about even when the companion has just left: it cannot say them any more. */
private val SaidWithoutCompanion = setOf(LoopPhase.WaitingOnApproval, LoopPhase.Retrying)

private const val HINT_MAX_LINES = 2

/** How long a phase lasts before its hint shows. */
internal const val HINT_AFTER_MILLIS = 2_000L
private const val DIM_ALPHA = 0.6f
