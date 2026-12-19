package ca.oculair.baken.ui.shell.sidebar

import ca.oculair.baken.data.canvas.CanvasDocument
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.lens.LensDestination
import ca.oculair.baken.data.lens.WorkPlayMode
import ca.oculair.baken.data.chat.runtime.ConversationListGroups
import ca.oculair.baken.data.chat.runtime.ConversationListOrder
import ca.oculair.baken.data.chat.runtime.displayTitle
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.util.time.TimeLabels
import ca.oculair.baken.data.catalog.lineage.ConversationParent
import ca.oculair.baken.data.catalog.lineage.LineageDivergence
import ca.oculair.baken.data.catalog.lineage.LineageProvenance
import ca.oculair.baken.data.catalog.lineage.divergenceBranches
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import ca.oculair.baken.data.lanes.ConversationLane

/** Which conversations a host marks: the open one, the one whose agent is working, those being deleted. */
data class ShellConversationMarks(
    val selectedId: String? = null,
    val thinkingId: String? = null,
    val deletingIds: Set<String> = emptySet(),
    /** Pinned conversations, listed first. */
    val pinnedIds: Set<String> = emptySet(),
    /**
     * Each branch's parent, from the host's catalog session tree (catalog-v1 §6.4), for "Forked from …";
     * a divergence's parent also says which node wrote its stranded line and when.
     */
    val parentIds: Map<String, ConversationParent> = emptyMap(),
    /** Settled conversations, listed after the active ones. */
    val settledIds: Set<String> = emptySet(),
    /** Each marked conversation's emoji. */
    val markers: Map<String, String> = emptyMap(),
)

/**
 * What a host knows about its sidebar, in platform-neutral terms. The host
 * has already scoped [conversations] to the agent and the filter, and [canvases] to the filter;
 * [archivedConversations] are every archived chat (the Archived chats dialog).
 */
data class ShellSidebarInput(
    val agent: ShellPanelAgent,
    val mode: WorkPlayMode = WorkPlayMode.Work,
    val home: Boolean = false,
    val selectedSection: LensDestination? = null,
    val settingsSelected: Boolean = false,
    val archiveFilter: ShellArchiveFilter = ShellArchiveFilter.Active,
    val conversations: List<ChatConversationSummary> = emptyList(),
    val archivedConversations: List<ChatConversationSummary> = emptyList(),
    val marks: ShellConversationMarks = ShellConversationMarks(),
    val chatOptions: ShellChatOptionsState? = null,
    val canvases: List<CanvasDocument> = emptyList(),
    val activeCanvasId: CanvasId? = null,
    val archivedCanvasIds: Set<CanvasId> = emptySet(),
)

/** Which canvases the panel lists and how: the focused agent's first, the filter, and the one open in a pane. */
data class ShellCanvasScope(
    /** The focused agent, whose canvases lead; null lists every canvas by recency alone. */
    val agentId: AgentId? = null,
    val filter: ShellArchiveFilter = ShellArchiveFilter.Active,
    val archivedIds: Set<CanvasId> = emptySet(),
    val activeCanvasId: CanvasId? = null,
) {
    /** Whether [canvas] was made with the focused agent. */
    fun isAgents(canvas: CanvasDocument): Boolean = agentId != null && canvas.agentId == agentId.value
}

/** Pure mapping from the platform-neutral conversation summaries to the panel's rows. */
object ShellSidebarMapping {
    /** The agent panel a host's [input] draws, its times relative to [now]. */
    fun panelState(input: ShellSidebarInput, now: Instant): ShellAgentPanelState {
        val context = ConversationRowContext(
            provenance = provenanceAt(now),
            timeLabel = { raw: String -> TimeLabels.ageLabel(raw, now) },
            knownIds = (input.conversations + input.archivedConversations).mapTo(mutableSetOf()) { it.id },
        )
        return ShellAgentPanelState(
            agent = input.agent,
            mode = input.mode,
            home = input.home,
            selectedSection = input.selectedSection,
            settingsSelected = input.settingsSelected,
            archiveFilter = input.archiveFilter,
            conversations = conversationRows(input.conversations, input.marks, context),
            archivedConversations = conversationRows(input.archivedConversations, input.marks, context),
            chatOptions = input.chatOptions,
            canvases = canvasRows(
                input.canvases,
                // The host has already scoped the canvases to its filter, so none is applied again here.
                ShellCanvasScope(
                    input.agent.agentId?.let(::AgentId), ShellArchiveFilter.All, input.archivedCanvasIds, input.activeCanvasId,
                ),
                now,
            ),
        )
    }

    /**
     * The canvases the device can see under [scope]'s filter: the focused agent's first, then the
     * rest, each group most recently edited first. Every host's panel lists them this way.
     */
    fun canvasRows(canvases: List<CanvasDocument>, scope: ShellCanvasScope, now: Instant): List<ShellCanvasRowModel> =
        canvases
            .filter { scope.filter.admits(it.id in scope.archivedIds) }
            .sortedWith(compareByDescending<CanvasDocument> { scope.isAgents(it) }.thenByDescending { it.updatedAtEpochMs })
            .map { canvas ->
                ShellCanvasRowModel(
                    id = canvas.id,
                    title = canvas.title,
                    timeLabel = TimeLabels.age(Instant.fromEpochMilliseconds(canvas.updatedAtEpochMs), now),
                    selected = canvas.id == scope.activeCanvasId,
                    archived = canvas.id in scope.archivedIds,
                )
            }

    /** The placeholder preview a conversation carries before its messages load; never shown. */
    private const val LOADING_PREVIEW = "Loaded from backend"

    /**
     * [conversations] as panel rows, the pinned ones first and the settled ones last (each group
     * keeps its order).
     * [timeLabel] turns a summary's `updatedAtLabel` into the row's trailing time (see
     * [TimeLabels.ageLabel]).
     */
    fun conversationRows(
        conversations: List<ChatConversationSummary>,
        marks: ShellConversationMarks,
        timeLabel: (String) -> String,
    ): List<ShellConversationRowModel> = conversationRows(conversations, marks, provenanceAt(Clock.System.now()), timeLabel)

    /** [conversationRows] with a divergence's provenance line written by [provenance]. */
    fun conversationRows(
        conversations: List<ChatConversationSummary>,
        marks: ShellConversationMarks,
        provenance: (LineageDivergence) -> String,
        timeLabel: (String) -> String,
    ): List<ShellConversationRowModel> = conversationRows(conversations, marks, ConversationRowContext(provenance, timeLabel))

    internal class ConversationRowContext(
        val provenance: (LineageDivergence) -> String,
        val timeLabel: (String) -> String,
        val knownIds: Set<String> = emptySet(),
    )

    internal fun conversationRows(
        conversations: List<ChatConversationSummary>,
        marks: ShellConversationMarks,
        context: ConversationRowContext,
    ): List<ShellConversationRowModel> {
        val hostListed = conversations.mapTo(mutableSetOf()) { it.id }
        val divergences = ShellDivergenceRows(marks.parentIds.divergenceBranches(), context.provenance)
        val listed = divergences.withStrandedLines(conversations, context.knownIds)
        val titles = listed.associate { it.id to it.displayTitle() }
        val ordered = ConversationListOrder.arrange(listed, ConversationListGroups(marks.pinnedIds, marks.settledIds)) { it.id }
        return ordered.map { conversation ->
            ShellConversationRowModel(
                id = conversation.id,
                title = conversation.displayTitle(),
                preview = cleanPreview(conversation.lastMessagePreview),
                timeLabel = context.timeLabel(conversation.updatedAtLabel),
                selected = conversation.id == marks.selectedId,
                thinking = conversation.id == marks.thinkingId,
                deleting = conversation.id in marks.deletingIds,
                archived = conversation.archived,
                unreadCount = conversation.unreadCount,
                lane = ConversationLane.fromTags(conversation.tags),
                pinned = conversation.id in marks.pinnedIds,
                settled = conversation.id in marks.settledIds,
                marker = marks.markers[conversation.id],
                forkedFrom = marks.parentIds[conversation.id]?.let { parent -> titles[parent.conversationId] ?: UNLISTED_PARENT },
                divergence = divergences.row(conversation.id, synthetic = conversation.id !in hostListed),
            )
        }
    }

    /** A divergence's provenance line as of [now], in this device's zone. */
    fun provenanceAt(now: Instant): (LineageDivergence) -> String =
        { LineageProvenance.line(it, now, TimeZone.currentSystemDefault()) }

    /** A fork whose source is not in the list (archived, another agent's, or gone). */
    const val UNLISTED_PARENT = "an earlier chat"

    /** The preview line under a title: trimmed, and blank for the loading placeholder. */
    fun cleanPreview(raw: String): String =
        raw.trim().takeUnless { it.equals(LOADING_PREVIEW, ignoreCase = true) }.orEmpty()
}
