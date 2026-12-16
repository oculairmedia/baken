package com.letta.mobile.data.timeline

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.chat.projection.CanvasArtifactReceipts
import com.letta.mobile.data.chat.projection.ChatDisplayMode
import com.letta.mobile.data.chat.projection.buildChatRenderModel
import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.timeline.CanonicalTimelinePresentation.Row
import kotlinx.coroutines.CancellationException

private const val MAX_EMPTY_ARCHIVE_PAGES = 4

/** Only the immutable prefix is paged. Never reconcile a second live tail against the feed. */
internal fun feedArchive(
    selection: TimelineEngineSelection,
    transport: TimelineTransport,
    budget: TimelinePageBudget,
    initial: List<ChatRenderItem>,
) = Pager(
    config = PagingConfig(
        pageSize = budget.maxMetadataRows,
        initialLoadSize = budget.maxMetadataRows,
        enablePlaceholders = false,
    ),
) { feedArchiveSource(selection, transport, budget, initial) }.flow

internal fun feedArchiveSource(
    selection: TimelineEngineSelection,
    transport: TimelineTransport,
    budget: TimelinePageBudget,
    initial: List<ChatRenderItem>,
): PagingSource<TimelineContinuation, Row> {
    // Each pager refresh owns a fresh cursor history, including retries within that generation.
    val visited = mutableSetOf<TimelineContinuation>()
    return object : PagingSource<TimelineContinuation, Row>() {
        private val boundary = initial.archiveBoundary()
        private val seen = initial.flatMap { it.messagesInOrder() }
            .flatMapTo(mutableSetOf()) { listOfNotNull(it.id.removeSuffix(":REASONING"), it.clientMessageId) }
        private var emptyPages = 0

        override fun getRefreshKey(state: PagingState<TimelineContinuation, Row>): TimelineContinuation? = null

        override suspend fun load(params: LoadParams<TimelineContinuation>): LoadResult<TimelineContinuation, Row> = try {
            val cursor = params.key ?: boundary
            val request = TimelineRemotePageRequest(
                selection.scope, TimelineRequestId("archive-${visited.size}"), selection.generation,
                TimelineRemoteOrder.NewestFirst, cursor, budget,
            )
            val page = transport.listConversationMessagePage(request)
            check(page is TimelineRemotePageResult.Page) { "Archive request did not return a page" }
            check(page.nextContinuation != cursor && page.nextContinuation !in visited) {
                "Archive cursor did not advance"
            }
            val rows = project(page)
            emptyPages = nextEmptyPageCount(emptyPages, rows, page.nextContinuation)
            if (emptyPages >= MAX_EMPTY_ARCHIVE_PAGES) {
                emptyPages = 0
                error("No visible history in consecutive archive pages")
            }
            visited.add(cursor)
            page.records.forEach { seen.add(it.identity.value) }
            LoadResult.Page(rows, prevKey = null, nextKey = page.nextContinuation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TimelineRemotePageException) {
            LoadResult.Error(failure)
        } catch (failure: IllegalStateException) {
            LoadResult.Error(failure)
        }

        private fun project(page: TimelineRemotePageResult.Page) = page.archiveRows(selection, seen)
    }
}

private fun List<ChatRenderItem>.archiveBoundary(): TimelineContinuation =
    lastOrNull()?.messagesInOrder()?.firstOrNull()?.id?.removeSuffix(":REASONING")
        ?.takeIf { it.isNotBlank() }?.let { TimelineContinuation.Before(TimelineMessageId(it)) }
        ?: TimelineContinuation.Initial

// Paging automatically appends through empty pages, even when the cursor advances.
private fun nextEmptyPageCount(previous: Int, rows: List<Row>, next: TimelineContinuation?): Int =
    if (rows.isEmpty() && next != null) previous + 1 else 0

private fun TimelineRemotePageResult.Page.archiveRows(selection: TimelineEngineSelection, seen: Set<String>): List<Row> {
    val scope = selection.scope
    val empty = TimelineReducerState(Timeline(conversationId = scope.conversationId))
    val messages = records.map { it.message }.filterNot {
        it.id in seen || it.otid in seen || it.logicalMessageId in seen
    }
    val state = reduceProductionMutation(empty, TimelineMutation.ReconcileSnapshot(1L, messages)).next
    return state.feedItems(AgentId(requireNotNull(scope.agentId))).map { item ->
        Row(TimelineMessageId(item.key), revision = 0L, item = item)
    }
}

internal fun TimelineReducerState.feedItems(agent: AgentId): List<ChatRenderItem> {
    val events = timeline.events.filterIsInstance<TimelineEvent.Confirmed>()
    val receipts = CanvasArtifactReceipts.attach(events)
    val messages = events.mapNotNull { event ->
        timelineEventToUiMessage(event, agent.value, receipts[CanvasArtifactReceipts.eventKey(event)].orEmpty())
    }.withPromptOwnedRunIds()
    return buildChatRenderModel(messages, ChatDisplayMode.Interactive, agent.value).renderItems.map { it.keyedByOwnRecords() }
}
