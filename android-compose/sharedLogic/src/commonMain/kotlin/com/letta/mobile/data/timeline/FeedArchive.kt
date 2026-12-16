package com.letta.mobile.data.timeline

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.feed.client.FeedRowProjector
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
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
) { FeedArchiveSource(selection, transport, budget, initial) }.flow

internal class FeedArchiveSource(
    private val selection: TimelineEngineSelection,
    private val transport: TimelineTransport,
    private val budget: TimelinePageBudget,
    initial: List<ChatRenderItem>,
) : PagingSource<TimelineContinuation, Row>() {
    private val boundary = initial.lastOrNull()?.messagesInOrder()?.firstOrNull()?.id
        ?.removeSuffix(":REASONING")?.takeIf { it.isNotBlank() }
    private val seen = initial.flatMap { it.messagesInOrder() }
        .flatMapTo(mutableSetOf()) { listOfNotNull(it.id.removeSuffix(":REASONING"), it.clientMessageId) }
    private val visited = mutableSetOf<TimelineContinuation>()
    private var emptyPages = 0

    override fun getRefreshKey(state: PagingState<TimelineContinuation, Row>): TimelineContinuation? = null

    override suspend fun load(params: LoadParams<TimelineContinuation>): LoadResult<TimelineContinuation, Row> = try {
        val cursor = params.key ?: boundary?.let { TimelineContinuation.Before(TimelineMessageId(it)) }
            ?: TimelineContinuation.Initial
        val request = TimelineRemotePageRequest(
            selection.scope, TimelineRequestId("archive-${visited.size}"), selection.generation,
            TimelineRemoteOrder.NewestFirst, cursor, budget,
        )
        val page = transport.listConversationMessagePage(request)
        check(page is TimelineRemotePageResult.Page && page.nextContinuation != cursor && page.nextContinuation !in visited) {
            "Archive cursor did not advance"
        }
        val rows = project(page)
        // Paging automatically appends through empty pages. Bound that work even when cursors advance.
        if (rows.isEmpty() && page.nextContinuation != null && ++emptyPages >= MAX_EMPTY_ARCHIVE_PAGES) {
            emptyPages = 0
            error("No visible history in consecutive archive pages")
        }
        if (rows.isNotEmpty()) emptyPages = 0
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

    private fun project(page: TimelineRemotePageResult.Page): List<Row> {
        val scope = selection.scope
        val projector = FeedRowProjector(AgentId(requireNotNull(scope.agentId)), ConversationId(scope.conversationId))
        val messages = page.records.map { it.message }.filterNot {
            it.id in seen || it.otid in seen || it.logicalMessageId in seen
        }
        return projector.archive(messages).map { item ->
            Row(TimelineMessageId(item.key), revision = 0L, item = item)
        }
    }
}
