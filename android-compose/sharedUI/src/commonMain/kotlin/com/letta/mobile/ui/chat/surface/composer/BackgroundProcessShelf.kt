package com.letta.mobile.ui.chat.surface.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.letta.mobile.ui.components.disclosure.LettaDisclosureHeader
import com.letta.mobile.ui.components.row.LettaHangingRow
import com.letta.mobile.data.transport.appserver.AppServerBackgroundProcess
import com.letta.mobile.ui.components.foundation.LettaChip
import com.letta.mobile.ui.components.foundation.LettaClickTarget
import com.letta.mobile.ui.chat.ChatColumnMaxWidth
import com.letta.mobile.ui.host.LettaConfirmPane
import com.letta.mobile.ui.host.LettaConfirmRequest
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.icons.LettaIcons

/** The shared composer shelf for active App Server `device_status.background_processes`. */
@Composable
fun BackgroundProcessShelf(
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
    if (processes.isEmpty()) return

    var expanded by remember { mutableStateOf(false) }
    Column(modifier.widthIn(max = ChatColumnMaxWidth).fillMaxWidth().testTag("background_process_shelf")) {
        LettaDisclosureHeader(expanded, { expanded = !expanded }, Modifier.testTag("running_tasks_toggle")) {
            val label = if (processes.size == 1) "1 task running" else "${processes.size} tasks running"
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (expanded) {
            LazyColumn(Modifier.heightIn(max = 176.dp).padding(horizontal = LettaDimens.Space.sm)) {
                items(processes, key = { it.id }) { process ->
                    BackgroundProcessItem(
                        process = process,
                        onStop = onStop,
                        onClick = onOpen?.takeIf { process.type == AGENT_TASK }?.let { open -> { open(process) } },
                    )
                }
            }
        }
    }
}

@Composable
private fun BackgroundProcessItem(
    process: AppServerBackgroundProcess,
    onStop: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val kindLabel = when (process.type) {
        "monitor" -> "Monitor"
        AGENT_TASK -> "Agent task"
        "bash" -> "Bash"
        "workflow" -> "Workflow"
        else -> "Process"
    }
    var confirmedAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val description = process.description?.lineSequence()?.firstOrNull()
        ?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        ?.trim()?.take(80)?.takeIf { it.isNotEmpty() }
    LettaHangingRow(
        modifier = modifier.padding(vertical = LettaDimens.Space.xs),
        leading = { Text(kindLabel, style = MaterialTheme.typography.labelSmall) },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        ) {
            LettaChip(
                text = description ?: kindLabel,
                target = LettaClickTarget.Inline,
                onClick = onClick,
                modifier = Modifier.weight(1f).testTag("process_item_${process.id}"),
            )
            if (onStop != null) IconButton(
                onClick = { confirmedAction = { onStop(process.id) } },
                modifier = Modifier.size(LettaDimens.Control.iconButtonSm),
            ) {
                Icon(
                    imageVector = LettaIcons.Close,
                    contentDescription = "Stop process ${process.id}",
                    modifier = Modifier.size(LettaDimens.Control.iconSm),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    confirmedAction?.let { stop ->
        StopProcessConfirmDialog(
            processId = process.id,
            onConfirm = { confirmedAction = null; stop() },
            onDismiss = { confirmedAction = null },
        )
    }
}

/** The process type of a dispatched subagent's run. */
private const val AGENT_TASK = "agent_task"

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
