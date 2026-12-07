package com.letta.mobile.ui.chat.subagents

import com.letta.mobile.ui.components.foundation.LettaPanel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.subagents.projectSubagentRoster
import com.letta.mobile.data.subagents.rosterKey
import com.letta.mobile.ui.chat.taskslots.ComposerTaskRow
import com.letta.mobile.ui.chat.taskslots.ProvideComposerTaskRows
import kotlin.time.Clock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import com.letta.mobile.data.subagents.SubagentRosterItem
import com.letta.mobile.data.subagents.SubagentRosterStatus
import com.letta.mobile.ui.chat.AgentActivity
import com.letta.mobile.ui.chat.AgentActivityOrb
import com.letta.mobile.ui.components.row.LettaHangingRow
import com.letta.mobile.ui.components.row.LettaHangingRowAction
import com.letta.mobile.ui.components.row.LettaListRowSpec
import com.letta.mobile.ui.components.list.RosterListRow
import com.letta.mobile.ui.components.list.RosterRowSlots
import com.letta.mobile.ui.components.list.RosterRowState
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.tokens.LettaTextStyles
import com.letta.mobile.ui.components.line.StatusTone
import com.letta.mobile.ui.components.foundation.StatusGlyph
import com.letta.mobile.ui.components.foundation.LettaClickTarget
import com.letta.mobile.ui.components.foundation.lettaClickable

@Composable
internal fun RunningCard(
    item: SubagentRosterItem,
    onOpenConversation: OpenSubagentConversation?,
    onDismiss: ((SubagentRosterItem) -> Unit)?,
    onOpen: (() -> Unit)? = null,
    trailingAction: @Composable () -> Unit = {},
) {
    var expanded by remember(item.key) { mutableStateOf(false) }
    val canExpand = item.activity.size > 1
    val expandToggle = if (onOpen != null) {
        Modifier.lettaClickable(role = Role.Button, target = LettaClickTarget.Inline, onClick = onOpen)
    } else if (canExpand) {
        Modifier.lettaClickable(role = Role.Button, target = LettaClickTarget.Inline, onClick = { expanded = !expanded })
    } else {
        Modifier
    }
    val orbActivity = if (item.status == SubagentRosterStatus.QUIET) AgentActivity.Idle else AgentActivity.Working
    val visibleLines = if (expanded) item.activity else item.activity.takeLast(1)
    // No outline: the tonal surface step (surfaceContainer over surfaceContainerLow) separates the cards.
    LettaPanel(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = LettaDimens.Space.lg * item.depth)
            .testTag(SubagentRosterTag.RUNNING.of(item.key)),
        border = false,
    ) {
        LettaHangingRow(
            leading = { AgentActivityOrb(size = LettaDimens.Orb.sm, activity = orbActivity) },
            modifier = Modifier
                .then(expandToggle)
                .padding(horizontal = LettaDimens.Space.md, vertical = LettaDimens.Space.lg),
        ) {
            TitleBlock(item)
            visibleLines.forEach { line -> ActivityLine(line) }
            CardActions(item, onOpenConversation, onDismiss)
        }
        trailingAction()
    }
}

/** The card's actions share one row: the conversation first (primary ink), dismiss after it (destructive). */
@Composable
private fun CardActions(
    item: SubagentRosterItem,
    onOpenConversation: OpenSubagentConversation?,
    onDismiss: ((SubagentRosterItem) -> Unit)?,
) {
    if (onOpenConversation == null && onDismiss == null) return
    Row(horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.md)) {
        ConversationAction(item, onOpenConversation)
        if (onDismiss != null) {
            LettaHangingRowAction(label = "Dismiss", onClick = { onDismiss(item) }, destructive = true)
        }
    }
}

/** An ended (or background) run: the shared roster row, its status glyph leading and its conversation trailing. */
@Composable
internal fun EndedRow(
    item: SubagentRosterItem,
    row: RosterRowState,
    onOpenConversation: OpenSubagentConversation?,
    onDismiss: ((SubagentRosterItem) -> Unit)?,
) {
    RosterListRow(
        spec = LettaListRowSpec(
            title = item.title,
            subtitle = item.subtitle(),
            subtitleLines = 2,
            subtitleTag = SubagentRosterTag.SUBTITLE.of(item.key),
            trailing = item.identity.label,
        ),
        row = row,
        slots = RosterRowSlots(
            leading = { RosterStatusGlyph(item.status) },
            end = {
                ConversationAction(item, onOpenConversation)
                if (onDismiss != null) TextButton(onClick = { onDismiss(item) }) { Text("Dismiss") }
            },
        ),
        modifier = Modifier
            .padding(start = LettaDimens.Space.lg * item.depth)
            .testTag(SubagentRosterTag.ENDED.of(item.key)),
    )
}

/** A check or an error mark once ended; a background run still going keeps its orb. */
@Composable
internal fun RosterStatusGlyph(status: SubagentRosterStatus) {
    if (!status.isTerminal) {
        AgentActivityOrb(size = LettaDimens.Control.icon, activity = AgentActivity.Working)
        return
    }
    val failed = status == SubagentRosterStatus.FAILED || status == SubagentRosterStatus.CANCELLED
    StatusGlyph(
        tone = if (failed) StatusTone.Failed else StatusTone.Completed,
        contentDescription = statusWord(status),
        size = LettaDimens.Control.icon,
    )
}

@Composable
private fun TitleBlock(item: SubagentRosterItem) {
    Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.hair)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = item.title,
                style = LettaTextStyles.titleSemibold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            ExternalAgentBadge(item.identity, testTag = SubagentRosterTag.BADGE.of(item.key))
        }
        Text(
            text = item.subtitle(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // Two lines, so a phone's narrow card keeps its elapsed time, tool count and tokens
            // visible; the model sits last and is the one segment that may wrap.
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(SubagentRosterTag.SUBTITLE.of(item.key)),
        )
    }
}

@Composable
internal fun ActivityLine(text: String) {
    Text(
        text = "› $text",
        style = LettaTextStyles.mono,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ConversationAction(item: SubagentRosterItem, onOpenConversation: OpenSubagentConversation?) {
    if (onOpenConversation == null || !item.canOpenConversation) return
    LettaHangingRowAction(
        label = "View conversation",
        onClick = { onOpenConversation(item) },
        tag = SubagentRosterTag.OPEN.of(item.key),
    )
}

/** Binds the existing scoped registry rows to the mobile composer's task slots. */
@Composable
fun ProvideComposerSubagents(
    conversationId: String?,
    entries: List<SubagentEntry>,
    open: ((String, String?, String) -> Unit)?,
    content: @Composable () -> Unit,
) {
    val scoped = remember(conversationId, entries) {
        if (conversationId == null) emptyList() else entries.filter {
            it.toolCallId.isNotBlank() && (it.parentConversationId == null || it.parentConversationId == conversationId)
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
