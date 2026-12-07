package com.letta.mobile.ui.chat.subagents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.subagents.SubagentRosterItem
import com.letta.mobile.data.subagents.projectSubagentRoster
import com.letta.mobile.data.subagents.rosterKey
import com.letta.mobile.ui.chat.taskslots.ComposerTaskRow
import com.letta.mobile.ui.chat.taskslots.ProvideComposerTaskRows
import com.letta.mobile.ui.components.foundation.LettaClickTarget
import com.letta.mobile.ui.components.foundation.lettaClickable
import com.letta.mobile.ui.theme.LettaDimens
import kotlin.time.Clock

/** Binds the existing scoped registry rows to the mobile composer's task slots. */
@Composable
fun ProvideComposerSubagents(
    conversationId: ConversationId?,
    entries: List<SubagentEntry>,
    open: ((String, String?, String) -> Unit)?,
    content: @Composable () -> Unit,
) {
    val scoped = remember(conversationId, entries) {
        if (conversationId == null) emptyList() else entries.filter {
            it.toolCallId.isNotBlank() && (it.parentConversationId == null || it.parentConversationId == conversationId.value)
        }
    }
    val rows = remember(scoped, open) {
        val entriesByKey = scoped.associateBy(SubagentEntry::rosterKey)
        projectSubagentRoster(scoped, Clock.System.now().toEpochMilliseconds()).running.map { item ->
            ComposerTaskRow(item.key, setOfNotNull(item.toolCallId, entriesByKey[item.key]?.taskId)) { stop ->
                val onOpen = open?.let { action -> { action(item.toolCallId, item.childAgentId, item.title) } }
                ComposerSubagentRow(item, onOpen, stop)
            }
        }
    }
    ProvideComposerTaskRows(rows, content)
}

/** A compact shelf entry; the full roster and todo sheet remain the details surfaces. */
@Composable
private fun ComposerSubagentRow(
    item: SubagentRosterItem,
    onOpen: (() -> Unit)?,
    trailingAction: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("composer_task_${item.key}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        Row(
            modifier = Modifier.weight(1f).semantics { stateDescription = statusWord(item.status) }.then(
                if (onOpen == null) Modifier else Modifier.lettaClickable(
                    role = Role.Button,
                    onClickLabel = "Open task details",
                    target = LettaClickTarget.Inline,
                    onClick = onOpen,
                ),
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            RosterStatusGlyph(item.status)
            Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
        }
        trailingAction()
    }
}
