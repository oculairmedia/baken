package ca.oculair.baken.data.timeline

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.chat.projection.CanvasArtifactReceipt
import ca.oculair.baken.data.chat.projection.CanvasArtifactReceipts
import ca.oculair.baken.data.chat.projection.ChatDisplayMode
import ca.oculair.baken.data.chat.projection.buildChatRenderModel
import ca.oculair.baken.data.chat.projection.timelineEventToUiMessage
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.SyntheticSkillEnvelopeDetector
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation.Row
import ca.oculair.baken.data.timeline.presentation.RoutedFeedRows
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import ca.oculair.baken.data.model.decodeAppServerMessageList
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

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
            val route = initial as? RoutedFeedRows<*>
            val page = route?.readArchive?.let { readRoutedArchive(it, request) } ?: transport.listConversationMessagePage(request)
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
    val messages = records.map { it.message }.filterNot {
        it.id in seen || it.otid in seen || it.logicalMessageId in seen
    }
    // Archive records are already chronological and authoritative, not drafts to merge by text prefix.
    val events = messages.filterNot(SyntheticSkillEnvelopeDetector::isSyntheticSkillEnvelope)
        .mapIndexedNotNull { index, message -> message.toTimelineEvent(position = (index + 1).toDouble()) }
        .filterNot { it.messageType == TimelineMessageType.TOOL_RETURN }
    val timeline = Timeline(conversationId = scope.conversationId, events = events.toTimelinePersistentList())
    val state = TimelineReducerState(enrichTimelineFromSnapshot(timeline, messages))
    return state.feedItems(AgentId(requireNotNull(scope.agentId))).map { item ->
        Row(TimelineMessageId(item.key), revision = 0L, item = item)
    }
}

internal fun TimelineReducerState.feedItems(agent: AgentId): List<ChatRenderItem> {
    val events = timeline.events.filterIsInstance<TimelineEvent.Confirmed>()
    val receipts = CanvasArtifactReceipts.attach(events)
    val messages = events.mapNotNull { event ->
        timelineEventToUiMessage(event, agent.value, receipts.forEvent(event))
    }
    return feedItemsFromMessages(agent, messages)
}

internal fun TimelineReducerState.feedItemsFromMessages(
    agent: AgentId,
    messages: List<UiMessage>,
): List<ChatRenderItem> =
    // Grouping can depend on other events; callers cache only its inputs, never its decisions.
    buildChatRenderModel(messages.withPromptOwnedRunIds(), ChatDisplayMode.Interactive, agent.value)
        .renderItems.map { it.keyedByOwnRecords() }

private fun Map<String, List<CanvasArtifactReceipt>>.forEvent(event: TimelineEvent.Confirmed): List<CanvasArtifactReceipt> =
    if (isEmpty()) emptyList() else this[CanvasArtifactReceipts.eventKey(event)].orEmpty()

private suspend fun readRoutedArchive(
    read: suspend (String) -> JsonElement?,
    request: TimelineRemotePageRequest,
): TimelineRemotePageResult {
    val cursor = (request.continuation as? TimelineContinuation.Before)?.messageId?.value
    val before = cursor?.let { "&before=${it.encodeURLParameter()}" }.orEmpty()
    val path = "/v1/conversations/${request.scope.conversationId}/messages?limit=${request.budget.maxMetadataRows}&order=desc$before"
    val result = read(path)
    val fields = result as? JsonObject
    val messages = decodeAppServerMessageList(result)
    val hasMore = (fields?.get("has_more") as? JsonPrimitive)?.booleanOrNull ?: (messages.size >= request.budget.maxMetadataRows)
    val next = (fields?.get("next_before") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?.let { TimelineContinuation.Before(TimelineMessageId(it)) }
    return TimelineRemotePageAdapter.fromMessages(request, messages, hasMore, next)
}
