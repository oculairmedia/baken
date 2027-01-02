package ca.oculair.baken.ui.shell.pages.conversations

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import ca.oculair.baken.ui.shell.sidebar.ShellArchiveFilter
import ca.oculair.baken.ui.shell.sidebar.ShellConversationMarks
import ca.oculair.baken.ui.shell.sidebar.ShellConversationRowModel
import ca.oculair.baken.ui.shell.sidebar.ShellSidebarMapping
import ca.oculair.baken.util.time.TimeLabels
import kotlin.time.Instant

/** One agent's conversations on the fleet conversations page, headed by the agent's name. */
@Immutable
internal data class ConversationsPageGroup(
    val agentId: String,
    val agentName: String,
    val rows: List<ShellConversationRowModel>,
)

/**
 *  (hard cut S16): everything the fleet conversations page draws. Rows are the
 * agent panel's conversation rows ([ShellConversationRowModel]); the pinned ones lead under "Pinned",
 * the rest are grouped by agent, most recently active agent first.
 */
@Immutable
internal data class ConversationsPageState(
    val pinned: List<ShellConversationRowModel> = emptyList(),
    val groups: List<ConversationsPageGroup> = emptyList(),
    val archiveFilter: ShellArchiveFilter = ShellArchiveFilter.Active,
    val loading: Boolean = false,
    /** A load failure with nothing cached to show. */
    val error: String? = null,
    /** The backend has no agents yet: the empty page offers to create the first. */
    val noAgents: Boolean = false,
) {
    /** Every row the page shows, in order. */
    val rows: List<ShellConversationRowModel> get() = pinned + groups.flatMap { it.rows }
}

/**
 * What the page asks its host to do. [conversations] are the agent panel's own conversation actions
 * (open, archive, delete, rename, pin, fork, the archive filter), keyed by conversation id; [rowMenu]
 * adds host entries after a row's shared menu (Android's conversation inspector).
 */
internal data class ConversationsPageActions(
    val conversations: ShellAgentPanelActions = ShellAgentPanelActions(),
    /** Reloads the conversations: the error's Retry, the pull on touch, the refresh on a pointer host. */
    val onReload: () -> Unit = {},
    val onCreateAgent: (() -> Unit)? = null,
    val rowMenu: (ShellConversationRowModel) -> List<LettaMenuItem> = { emptyList() },
    val browseOnly: Boolean = false,
    val hiddenLabel: String? = null,
    val showingHidden: Boolean = false,
    val onHidden: () -> Unit = {},
    val search: (@Composable () -> Unit)? = null,
    val pageEnd: (@Composable () -> Unit)? = null,
)

/** What a host knows about the fleet's conversations, in platform-neutral terms. */
internal data class ConversationsPageInput(
    /** Every conversation, most recent first; [ChatConversationSummary.agentId] groups them. */
    val conversations: List<ChatConversationSummary> = emptyList(),
    val archiveFilter: ShellArchiveFilter = ShellArchiveFilter.Active,
    val pinnedIds: Set<String> = emptySet(),
    /** Conversations with a run in flight: their rows pulse. */
    val workingIds: Set<String> = emptySet(),
    val loading: Boolean = false,
    val error: String? = null,
    val noAgents: Boolean = false,
)

/** Pure mapping from [ConversationsPageInput] to [ConversationsPageState]. */
internal object ConversationsPageMapping {
    fun state(input: ConversationsPageInput, now: Instant): ConversationsPageState {
        val timeLabel = { raw: String -> TimeLabels.ageLabel(raw, now) }
        val marks = ShellConversationMarks(pinnedIds = input.pinnedIds)
        val visible = input.conversations.filter { input.archiveFilter.admits(it.archived) }
        val rows = ShellSidebarMapping.conversationRows(visible, marks, timeLabel)
            .map { it.copy(thinking = it.id in input.workingIds) }
        val (pinned, rest) = rows.partition { it.pinned }
        return ConversationsPageState(
            pinned = pinned,
            groups = groupByAgent(rest, input.conversations),
            archiveFilter = input.archiveFilter,
            loading = input.loading,
            error = input.error.takeIf { input.conversations.isEmpty() },
            noAgents = input.noAgents,
        )
    }

    /** [rows] in their order, split by agent; an agent's group sits where its first row did. */
    internal fun groupByAgent(
        rows: List<ShellConversationRowModel>,
        summaries: List<ChatConversationSummary>,
    ): List<ConversationsPageGroup> {
        val byId = summaries.associateBy { it.id }
        return rows
            .groupBy { byId[it.id]?.agentId.orEmpty() }
            .map { (agentId, agentRows) ->
                ConversationsPageGroup(
                    agentId = agentId,
                    agentName = byId[agentRows.first().id]?.agentName?.takeIf { it.isNotBlank() } ?: agentId,
                    rows = agentRows,
                )
            }
    }
}
