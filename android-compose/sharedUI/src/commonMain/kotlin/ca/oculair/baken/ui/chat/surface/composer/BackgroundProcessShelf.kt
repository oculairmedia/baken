package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Row
import ca.oculair.baken.ui.scroll.WheelColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.ui.chat.taskslots.LocalComposerSubagents
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.components.disclosure.LettaFocusPreservingDisclosureHeader
import ca.oculair.baken.data.transport.appserver.AppServerBackgroundProcess
import ca.oculair.baken.ui.components.foundation.LettaClickTarget
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.host.LettaConfirmPane
import ca.oculair.baken.ui.host.LettaConfirmRequest
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.icons.LettaIcons
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.ui.components.foundation.StatusGlyph
import ca.oculair.baken.ui.components.line.StatusTone
import ca.oculair.baken.ui.components.foundation.lettaClickable
import androidx.compose.ui.semantics.Role

@Composable
internal fun ComposerRunningTasks(model: ComposerModel, modifier: Modifier, onEmpty: () -> Unit) {
    val processes = model.composer.backgroundProcesses
    if (processes.isEmpty() && LocalComposerSubagents.current.isEmpty()) {
        SideEffect(onEmpty)
        return
    }
    key(model.uiState.agentId, model.uiState.conversationState) {
        RunningTasksDisclosure(
            processes = processes,
            onStop = model.composer.stopScopedBackgroundProcess,
            modifier = modifier,
            // An agent task's id is its subagent's task id, used by the host to open it.
            onOpen = model.host.openSubagent?.let { open ->
                { process -> open(process.id, null, process.description.orEmpty()) }
            },
        )
    }
}

/** The shared composer shelf for active App Server `device_status.background_processes`. */
@Composable
internal fun BackgroundProcessShelf(
    processes: List<AppServerBackgroundProcess>,
    onStop: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpen: ((AppServerBackgroundProcess) -> Unit)? = null,
) {
    RunningTasksDisclosure(processes, onStop, modifier, onOpen)
}

@Composable
internal fun RunningTasksDisclosure(
    processes: List<AppServerBackgroundProcess>,
    onStop: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onOpen: ((AppServerBackgroundProcess) -> Unit)? = null,
) {
    val subagents = LocalComposerSubagents.current
    val processesByKey = subagents.associate { item ->
        item.key to processes.firstOrNull { it.type == AGENT_TASK && it.id in item.processIds }
    }
    val matchedIds = processesByKey.values.mapNotNull { it?.id }.toSet()
    val remaining = processes.filterNot { it.id in matchedIds }
    val count = remaining.size + subagents.size
    if (count == 0) return

    var expanded by remember { mutableStateOf(false) }
    Column(modifier.widthIn(max = ChatColumnMaxWidth).fillMaxWidth().testTag("background_process_shelf")) {
        LettaFocusPreservingDisclosureHeader(expanded, { expanded = !expanded }, Modifier.testTag("running_tasks_toggle")) {
            RunningTasksLabel(watching = remaining.count { it.watches }, count = count)
        }
        if (expanded) {
            WheelColumn(
                modifier = Modifier.heightIn(max = 176.dp),
            ) {
                items(remaining, key = { "process:${it.id}" }) { process ->
                    BackgroundProcessItem(
                        process = process,
                        onStop = onStop,
                        onClick = onOpen?.takeIf { process.type == AGENT_TASK }?.let { open -> { open(process) } },
                    )
                }
                items(subagents, key = { "agent:${it.key}" }) { item ->
                    item.content { processesByKey[item.key]?.let { ProcessStopControl(it, onStop) } }
                }
            }
        }
    }
}

/** Work and watches apart: a watch only waits, so it never reads as a running task. A still eye stands for the watches. */
@Composable
private fun RunningTasksLabel(watching: Int, count: Int) {
    val running = count - watching
    val work = when (running) {
        0 -> null
        1 -> "1 task running"
        else -> "$running tasks running"
    }
    val label = listOfNotNull(work, "$watching watching".takeIf { watching > 0 }).joinToString(" · ")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
        if (watching > 0) StatusGlyph(tone = StatusTone.Watching, modifier = Modifier.testTag("running_tasks_eye"))
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A monitor waits for something to happen; it does no work of its own. */
private val AppServerBackgroundProcess.watches: Boolean get() = type == MONITOR

@Composable
private fun BackgroundProcessItem(
    process: AppServerBackgroundProcess,
    onStop: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val kindLabel = when (process.type) {
        MONITOR -> "Monitor"
        AGENT_TASK -> "Agent task"
        "bash" -> "Bash"
        "workflow" -> "Workflow"
        else -> "Process"
    }
    val description = process.description?.lineSequence()?.firstOrNull()
        ?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        ?.trim()?.take(80)?.takeIf { it.isNotEmpty() }
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier.weight(1f).testTag("process_item_${process.id}").then(
                if (onClick == null) Modifier else Modifier.lettaClickable(
                    role = Role.Button, target = LettaClickTarget.Inline, onClick = onClick,
                ),
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            StatusGlyph(
                tone = if (process.watches) StatusTone.Watching else StatusTone.Working,
                contentDescription = if (process.watches) "$kindLabel watching" else "$kindLabel running",
                size = LettaDimens.Control.icon,
            )
            Text(description ?: kindLabel, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        }
        ProcessStopControl(process, onStop)
    }
}

@Composable
private fun ProcessStopControl(process: AppServerBackgroundProcess, onStop: ((String) -> Unit)?) {
    if (onStop == null) return
    val id = process.id
    var confirmedAction by remember(id) { mutableStateOf<(() -> Unit)?>(null) }
    IconButton(
        onClick = { confirmedAction = { onStop(id) } },
        modifier = Modifier.size(LettaDimens.Control.iconButtonSm),
    ) {
        Icon(
            LettaIcons.Close,
            contentDescription = "Stop process $id",
            modifier = Modifier.size(LettaDimens.Control.iconSm),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    confirmedAction?.let { stop ->
        StopProcessConfirmDialog(id, onConfirm = { confirmedAction = null; stop() }, onDismiss = { confirmedAction = null })
    }
}

/** The process type of a dispatched subagent's run. */
private const val AGENT_TASK = "agent_task"

/** The process type of a watch (Monitor, WatchPR). */
private const val MONITOR = "monitor"

@Composable
private fun StopProcessConfirmDialog(
    processId: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val request = LettaConfirmRequest(
        title = "Stop background process?",
        message = "This will stop process $processId immediately.",
        confirmLabel = "Stop",
    )
    LettaConfirmPane(request, onConfirm = onConfirm, onDismiss = onDismiss)
}
