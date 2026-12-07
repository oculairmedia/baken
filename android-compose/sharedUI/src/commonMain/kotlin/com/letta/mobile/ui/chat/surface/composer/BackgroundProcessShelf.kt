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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.subagents.projectSubagentRoster
import com.letta.mobile.data.subagents.rosterKey
import com.letta.mobile.ui.chat.subagents.RunningCard
import kotlin.time.Clock
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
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

internal val LocalComposerSubagents = compositionLocalOf { emptyList<SubagentEntry>() }

/** Supplies the mobile page's already scoped roster, without another registry subscription. */
@Composable
fun ProvideComposerSubagents(conversationId: String?, entries: List<SubagentEntry>, content: @Composable () -> Unit) {
    val scoped = remember(conversationId, entries) {
        if (conversationId == null) emptyList() else entries.filter {
            it.toolCallId.isNotBlank() && (it.parentConversationId == null || it.parentConversationId == conversationId)
        }
    }
    CompositionLocalProvider(LocalComposerSubagents provides scoped, content = content)
}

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
    openSubagent: ((String, String?, String) -> Unit)? = null,
) {
    val entries = LocalComposerSubagents.current
    val subagents = remember(entries) { projectSubagentRoster(entries, Clock.System.now().toEpochMilliseconds()).running }
    val entriesByKey = remember(entries) { entries.associateBy(SubagentEntry::rosterKey) }
    val processIdsByKey = subagents.associate { item ->
        val entry = entriesByKey[item.key]
        item.key to processes.firstOrNull { it.type == AGENT_TASK && (it.id == entry?.taskId || it.id == item.toolCallId) }?.id
    }
    val remaining = processes.filterNot { it.id in processIdsByKey.values }
    val count = remaining.size + subagents.size
    if (count == 0) return

    var expanded by remember { mutableStateOf(false) }
    val inputMode = LocalInputModeManager.current
    Column(modifier.widthIn(max = ChatColumnMaxWidth).fillMaxWidth().testTag("background_process_shelf")) {
        LettaDisclosureHeader(expanded, { expanded = !expanded }, Modifier.focusProperties { canFocus = inputMode.inputMode != InputMode.Touch }.testTag("running_tasks_toggle")) {
            val label = if (count == 1) "1 task running" else "$count tasks running"
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (expanded) {
            LazyColumn(Modifier.heightIn(max = 176.dp).padding(horizontal = LettaDimens.Space.sm)) {
                items(remaining, key = { "process:${it.id}" }) { process ->
                    BackgroundProcessItem(
                        process = process,
                        onStop = onStop,
                        onClick = onOpen?.takeIf { process.type == AGENT_TASK }?.let { open -> { open(process) } },
                    )
                }
                items(subagents, key = { "agent:${it.key}" }) { item ->
                    val open = openSubagent?.let { action -> { action(item.toolCallId, item.childAgentId, item.title) } }
                    RunningCard(item, onOpenConversation = null, onDismiss = null, onOpen = open) {
                        processIdsByKey[item.key]?.let { ProcessStopControl(it, onStop) }
                    }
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
            ProcessStopControl(process.id, onStop)
        }
    }
}

@Composable
private fun ProcessStopControl(id: String, onStop: ((String) -> Unit)?) {
    if (onStop == null) return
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
