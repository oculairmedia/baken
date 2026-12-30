package ca.oculair.baken.data.feed.client

import androidx.paging.PagingSource
import ca.oculair.baken.data.timeline.presentation.FeedFrame
import ca.oculair.baken.data.transport.appserver.appServerAdminRpcParams
import io.ktor.http.encodeURLParameter
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.timeline.feedArchiveSource
import ca.oculair.baken.data.timeline.feedItems
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineMutation
import ca.oculair.baken.data.timeline.TimelineReducerState
import ca.oculair.baken.data.timeline.reduceProductionMutation
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.data.timeline.TimelinePageBudget
import ca.oculair.baken.data.timeline.TimelineRemotePageAdapter
import kotlinx.serialization.json.JsonPrimitive
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.controller.node.iroh.feed.Conv
import ca.oculair.baken.data.controller.node.iroh.feed.Ids
import ca.oculair.baken.data.controller.node.iroh.feed.RouterFeedHost
import ca.oculair.baken.data.controller.node.iroh.feed.TurnName
import ca.oculair.baken.data.controller.node.iroh.feed.writerFor
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.MessageCreateRequest
import ca.oculair.baken.data.timeline.CanonicalPendingLocalStore
import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.InMemoryTimelineStore
import ca.oculair.baken.data.timeline.TimelineEnginePageOutcome
import ca.oculair.baken.data.timeline.TimelinePageProgress
import ca.oculair.baken.data.timeline.TimelineRemotePageRequest
import ca.oculair.baken.data.timeline.TimelineRemotePageResult
import ca.oculair.baken.data.timeline.TimelineStreamFrame
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import ca.oculair.baken.data.timeline.RecordingPresenter
import ca.oculair.baken.data.timeline.presentation.FeedRouteGeneration
import ca.oculair.baken.data.timeline.presentation.RoutedFeedRows
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Which source the shared presentation draws a conversation from, against one real host (journal, route, registry, push):
 * the host feed when the host serves and pushes it ([FeedTimelineSource.rowsFor]), the ledger otherwise, never both. A
 * feed-backed conversation performs no ledger reconcile (no `message.list` merge), a growing reply redraws only its own row,
 * and switching conversations rebinds the feed to the new one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedPresentationSelectionTest {
    /** The ledger's page source. Counts every `message.list` read; it has no history to give. */
    private class LedgerPages : TimelineTransport {
        var reads = 0
        var archive: ((TimelineRemotePageRequest) -> TimelineRemotePageResult)? = null

        override suspend fun listConversationMessagePage(
            request: TimelineRemotePageRequest,
            progress: TimelinePageProgress?,
        ): TimelineRemotePageResult {
            reads += 1
            archive?.let { return it(request) }
            return TimelineRemotePageResult.Page(request.requestId, request.selectionGeneration, emptyList(), null, false, 0)
        }

        override suspend fun sendConversationMessage(
            conversationId: ConversationId, request: MessageCreateRequest,
        ): Flow<LettaMessage> = error("no send here")

        override suspend fun streamConversation(conversationId: ConversationId): Flow<TimelineStreamFrame> = error("no stream here")

        override suspend fun listConversationMessages(
            conversationId: ConversationId, limit: Int?, after: String?, order: String?,
        ): List<LettaMessage> = error("no legacy hydration")

        override suspend fun listAgentMessages(
            agentId: AgentId, limit: Int?, order: String?, conversationId: ConversationId?,
        ): List<LettaMessage> = error("no legacy hydration")
    }

    private data class TestMessage(val turn: TurnName, val message: MessageId, val content: String, val seq: Int)

    private fun text(entry: TestMessage) = buildJsonObject {
        put("message_type", "assistant_message")
        put("id", "srv-${entry.message.value}")
        put("logical_message_id", entry.message.value)
        put("turn_id", entry.turn.value)
        put("content", entry.content)
        put("text_seq", entry.seq)
    }.toString()

    private suspend fun TestScope.settle() {
        advanceTimeBy(100)
        runCurrent()
    }

    private fun ChatRenderItem.text(): String = messagesInOrder().joinToString { it.content }

    private class Opened(
        val coordinator: CanonicalTimelineCoordinator,
        val owner: CanonicalTimelineCoordinator.Owner,
        val ledger: LedgerPages,
    )

    private suspend fun ledgerFor(conversation: ConversationId): Opened {
        val ledger = LedgerPages()
        val coordinator = CanonicalTimelineCoordinator(InMemoryTimelineStore(), ledger)
        return Opened(coordinator, coordinator.acquire(TimelineScope("backend", conversation.value, Ids.agent.value)), ledger)
    }

    private suspend fun TestScope.open(opened: Opened, link: FeedLink, conversation: ConversationId) =
        CanonicalTimelinePresentation.open(
            opened.coordinator, opened.owner, backgroundScope, feed = FeedTimelineSource.rowsFor(link, Ids.agent, conversation),
        )

    @Test
    fun archiveCursorReachesTheHostAsTheOriginalMessageId() {
        val cursor = "ui-msg-e312b233-b984-4be9-a941-231b34e371e8:reasoning:0"
        val after = "opaque+&=%3A"
        val path = "/v1/conversations/c/messages?limit=64&before=${cursor.encodeURLParameter()}&after=${after.encodeURLParameter()}"
        val params = appServerAdminRpcParams(path, null)
        assertEquals(JsonPrimitive(cursor), params["before"])
        assertEquals(JsonPrimitive(after), params["after"])
    }

    @Test
    fun advancingEmptyArchivePagesHaveABoundedLoadCount() = runTest {
        val opened = ledgerFor(Conv.default.conversation)
        val source = feedArchiveSource(opened.owner.selection, opened.ledger, TimelinePageBudget(8, 65536), emptyList())
        opened.ledger.archive = { request ->
            TimelineRemotePageResult.Page(
                request.requestId, request.selectionGeneration, emptyList(),
                TimelineContinuation.Before(TimelineMessageId("empty-${opened.ledger.reads}")),
                true, 0,
            )
        }
        var result = source.load(PagingSource.LoadParams.Refresh(null, 8, false))
        // Every cursor advances: cycle detection alone cannot bound this sequence.
        repeat(64) {
            val page = result as? PagingSource.LoadResult.Page ?: return@repeat
            val next = page.nextKey ?: return@repeat
            result = source.load(PagingSource.LoadParams.Append(next, 8, false))
        }
        assertTrue(
            result is PagingSource.LoadResult.Error ||
                (result as? PagingSource.LoadResult.Page)?.nextKey == null,
            "An empty advancing archive must stop or surface an error within 64 appends; reads=${opened.ledger.reads}",
        )
    }

    @Test
    fun archiveStartsBeforeFeedAndHonoursTrimmedContinuationWithoutRepeatingRows() = runTest {
        val conversation = Conv.default.conversation
        val opened = ledgerFor(conversation)
        fun message(id: String) = AssistantMessage(id, JsonPrimitive(id))
        val live = reduceProductionMutation(
            TimelineReducerState(Timeline(conversationId = conversation.value)),
            TimelineMutation.ReconcileSnapshot(1L, listOf(message("live"))),
        ).next.feedItems(Ids.agent)
        assertTrue(live.isNotEmpty())
        val source = feedArchiveSource(opened.owner.selection, opened.ledger, TimelinePageBudget(8, 65536), live)
        val next = TimelineContinuation.Before(TimelineMessageId("opaque"))
        opened.ledger.archive = { request ->
            assertEquals(TimelineContinuation.Before(TimelineMessageId("live")), request.continuation)
            TimelineRemotePageAdapter.fromMessages(request, listOf(message("older"), message("live")), true, next)
        }
        val first = source.load(PagingSource.LoadParams.Refresh(null, 8, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("older"), first.data.map { it.item.text() })
        assertEquals(next, first.nextKey)
        opened.ledger.archive = { request ->
            assertEquals(next, request.continuation)
            TimelineRemotePageAdapter.fromMessages(request, listOf(message("oldest"), message("older")), false)
        }
        val last = source.load(PagingSource.LoadParams.Append(next, 8, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("oldest"), last.data.map { it.item.text() })
        assertNull(last.nextKey)
        assertEquals(2, opened.ledger.reads)
    }

    @Test
    fun aFeedBackedConversationDrawsTheFeedRedrawsOnlyTheGrowingRowAndNeverReconcilesTheLedger() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val conv = Conv.default
        host.journal.writerFor(conv, TurnName("cm-1")).also {
            it.append(text(TestMessage(TurnName("cm-1"), MessageId("lm-1"), "Done earlier", 1)))
            it.close(true)
        }
        val running = host.journal.writerFor(conv, TurnName("cm-2")).also {
            it.append(text(TestMessage(TurnName("cm-2"), MessageId("lm-2"), "Wor", 1)))
        }
        val opened = ledgerFor(conv.conversation)
        val presentation = open(opened, host.device("phone"), conv.conversation)
        settle()

        assertTrue(presentation.isFeedBacked)
        val before = presentation.live.value
        assertEquals(setOf("Done earlier", "Wor"), before.map { it.text() }.toSet())
        val untouched = before.single { it.text() == "Done earlier" }

        running.append(text(TestMessage(TurnName("cm-2"), MessageId("lm-2"), "World", 2)))
        settle()

        val after = presentation.live.value
        assertEquals(before.map { it.key }, after.map { it.key }, "a growing reply keeps every row's key and place")
        assertSame(untouched, after.single { it.text() == "Done earlier" }, "the row nobody touched is the same instance")
        assertEquals(1, after.indices.count { after[it] !== before[it] }, "only the growing row is a new instance")
        assertEquals("World", after.single { it.key == before.single { row -> row.text() == "Wor" }.key }.text())

        assertEquals(TimelineEnginePageOutcome.Stale, opened.coordinator.reconcileRecent(opened.owner))
        assertEquals(0, opened.ledger.reads, "a feed-backed conversation never merges a message.list page into the ledger")
        presentation.close()
    }

    @Test
    fun attachPublishesOnlyTheNewHolderFrame() = runTest { assertSwitch("A", "B") }

    @Test
    fun detachPublishesOnlyThePrimaryFrame() = runTest { assertSwitch("B", "A") }

    private suspend fun TestScope.assertSwitch(previous: String, next: String) {
        val conversation = Conv.default.conversation
        val opened = ledgerFor(conversation)
        val generation = FeedRouteGeneration()
        val feed = MutableStateFlow<List<ChatRenderItem>?>(RoutedFeedRows(generation, null, snapshotRows(conversation, previous)))
        opened.ledger.archive = { request ->
            val key = (request.continuation as TimelineContinuation.Before).messageId.value
            val messages = listOf("past-$key", key).map { AssistantMessage(it, JsonPrimitive(it)) }
            TimelineRemotePageAdapter.fromMessages(request, messages, false)
        }
        val presentation = CanonicalTimelinePresentation.open(opened.coordinator, opened.owner, backgroundScope, feed = { feed })
        val frames = assertNotNull(presentation.feedFrame)
        val observed = mutableListOf<List<String>?>()
        backgroundScope.launch {
            frames.collectLatest { frame ->
                if (frame == null) observed.add(null) else recordFrameRows(frame, observed)
            }
        }
        runCurrent()
        assertEquals(listOf(previous, "past-$previous"), observed.last())
        val saved = "past-$previous" to 12
        presentation.viewport = saved
        feed.value = RoutedFeedRows(generation, null, snapshotRows(conversation, previous))
        runCurrent()
        assertEquals(saved, presentation.viewport)
        val nextGeneration = FeedRouteGeneration()
        feed.value = RoutedFeedRows(nextGeneration, null, null)
        runCurrent()
        assertNull(observed.last())
        feed.value = RoutedFeedRows(nextGeneration, null, snapshotRows(conversation, next))
        runCurrent()
        assertEquals(listOf(next, "past-$next"), observed.last())
        assertNull(presentation.viewport, "The previous holder archive anchor must not be restored")
        assertTrue(observed.filterNotNull().all { rows ->
            rows.toSet().size == rows.size && (rows.all { it.endsWith(previous) } || rows.all { it.endsWith(next) })
        }, observed.toString())
        presentation.close()
    }

    private suspend fun TestScope.recordFrameRows(
        frame: FeedFrame<List<ChatRenderItem>, CanonicalTimelinePresentation.Row>,
        observed: MutableList<List<String>?>,
    ) = kotlinx.coroutines.coroutineScope {
        val presenter = RecordingPresenter<CanonicalTimelinePresentation.Row>(backgroundScope.coroutineContext)
        launch { frame.settled.collectLatest(presenter::collectFrom) }
        presenter.onPagesUpdatedFlow.collect {
            observed.add((frame.live + presenter.snapshot().items.map { it.item }).map { it.text() })
        }
    }

    @Test
    fun closingPresentationRetiresFeedAndArchiveWhileParentRemainsAlive() = runTest {
        val conversation = Conv.default.conversation
        val opened = ledgerFor(conversation)
        val feed = MutableStateFlow<List<ChatRenderItem>?>(snapshotRows(conversation, "first"))
        val presentation = CanonicalTimelinePresentation.open(opened.coordinator, opened.owner, backgroundScope, feed = { feed })
        val frames = assertNotNull(presentation.feedFrame)
        val presenter = RecordingPresenter<CanonicalTimelinePresentation.Row>(backgroundScope.coroutineContext)
        backgroundScope.launch { presentation.settled.collectLatest(presenter::collectFrom) }
        runCurrent()
        assertNotNull(frames.value)
        assertEquals(1, opened.ledger.reads)
        presentation.close()
        feed.value = snapshotRows(conversation, "after-close")
        runCurrent()
        assertTrue(backgroundScope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true)
        assertEquals(0, feed.subscriptionCount.value)
        assertEquals(1, opened.ledger.reads)
        assertNull(frames.value, "Closing must not retain a frame with an archive handle")
    }

    @Test
    fun oneHundredLiveUpdatesKeepTheOriginalArchiveRequest() = runTest { assertPinnedRequests(routed = true) }

    @Test
    fun noAttachedRouteKeepsTheOriginalPagingRequests() = runTest { assertPinnedRequests(routed = false) }

    private suspend fun TestScope.assertPinnedRequests(routed: Boolean) {
        val conversation = Conv.default.conversation
        val opened = ledgerFor(conversation)
        val generation = FeedRouteGeneration()
        fun rows(id: String): List<ChatRenderItem> {
            val items = snapshotRows(conversation, id)
            return if (routed) RoutedFeedRows(generation, null, items) else items
        }
        val feed = MutableStateFlow<List<ChatRenderItem>?>(rows("first"))
        val requests = mutableListOf<TimelineContinuation?>()
        opened.ledger.archive = { request ->
            requests.add(request.continuation)
            TimelineRemotePageAdapter.fromMessages(request, emptyList(), false)
        }
        val presentation = CanonicalTimelinePresentation.open(opened.coordinator, opened.owner, backgroundScope, feed = { feed })
        val presenter = RecordingPresenter<CanonicalTimelinePresentation.Row>(backgroundScope.coroutineContext)
        backgroundScope.launch { presentation.settled.collectLatest(presenter::collectFrom) }
        runCurrent()
        repeat(100) { index ->
            feed.value = rows("live-$index")
            runCurrent()
        }
        assertEquals(listOf<TimelineContinuation?>(TimelineContinuation.Before(TimelineMessageId("first"))), requests)
        presentation.close()
    }

    private fun snapshotRows(conversation: ConversationId, id: String): List<ChatRenderItem> =
        reduceProductionMutation(
            TimelineReducerState(Timeline(conversationId = conversation.value)),
            TimelineMutation.ReconcileSnapshot(1L, listOf(AssistantMessage(id, JsonPrimitive(id)))),
        ).next.feedItems(Ids.agent)

    @Test
    fun aHostWithoutThePushCapabilityKeepsTheLedgerPathUnchanged() = runTest {
        val host = RouterFeedHost(backgroundScope).withoutPush()
        val conv = Conv.default
        val device = host.device("phone")
        assertNull(FeedTimelineSource.rowsFor(device, Ids.agent, conv.conversation), "no push capability: no feed rows")
        val opened = ledgerFor(conv.conversation)
        val presentation = open(opened, device, conv.conversation)
        settle()

        assertFalse(presentation.isFeedBacked)
        assertTrue(host.reads.isEmpty(), "the ledger path never reads the feed")
        assertEquals(TimelineEnginePageOutcome.Applied, opened.coordinator.reconcileRecent(opened.owner))
        assertEquals(1, opened.ledger.reads, "the ledger path reconciles as it always did")
        presentation.close()
    }

    @Test
    fun aPromptTheFeedEchoesLeavesThePendingStoreAndIsDrawnOnce() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val conv = Conv.default
        val opened = ledgerFor(conv.conversation)
        val presentation = open(opened, host.device("phone"), conv.conversation)
        settle()
        val prompt = CanonicalPendingLocalStore.Record("cm-9", "Hi there", emptyList(), "2026-01-01T00:00:00Z")
        opened.coordinator.appendPending(opened.owner, prompt)
        settle()
        assertEquals(listOf("Hi there"), presentation.live.value.map { it.text() }, "an unsent prompt is drawn from pending")

        host.journal.writerFor(conv, TurnName("cm-9")).append(
            buildJsonObject {
                put("message_type", "user_message"); put("id", "cm-user-cm-9"); put("otid", "cm-9"); put("turn_id", "cm-9")
                put("logical_message_id", "um-9"); put("content", "Hi there")
            }.toString(),
        )
        settle()

        assertTrue(opened.owner.session.pending.value.none { it.otid == "cm-9" }, "the feed's echo confirmed the send")
        assertEquals(listOf("Hi there"), presentation.live.value.map { it.text() }, "the prompt is drawn once, from the feed")
        presentation.close()
    }

    @Test
    fun switchingConversationsRebindsTheFeedToTheNewOne() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val first = Conv.default
        val second = Conv.of("conv-2")
        host.journal.writerFor(first, TurnName("cm-1")).append(
            text(TestMessage(TurnName("cm-1"), MessageId("lm-1"), "First", 1)),
        )
        host.journal.writerFor(second, TurnName("cm-2")).append(
            text(TestMessage(TurnName("cm-2"), MessageId("lm-2"), "Second", 1)),
        )
        val phone = host.device("phone")

        val one = open(ledgerFor(first.conversation), phone, first.conversation)
        settle()
        assertEquals(listOf("First"), one.live.value.map { it.text() })
        one.close()

        val two = open(ledgerFor(second.conversation), phone, second.conversation)
        settle()
        assertEquals(listOf("Second"), two.live.value.map { it.text() })
        assertTrue(host.registry.isViewed(second.conversation), "the device now views the conversation it switched to")
        assertTrue(host.registry.isViewed(first.conversation), "and still follows the one it read first: a read never drops another")

        host.journal.writerFor(first, TurnName("cm-3")).append(
            text(TestMessage(TurnName("cm-3"), MessageId("lm-3"), "Elsewhere", 1)),
        )
        host.journal.writerFor(second, TurnName("cm-4")).append(
            text(TestMessage(TurnName("cm-4"), MessageId("lm-4"), "Here", 1)),
        )
        settle()
        assertEquals(setOf("Second", "Here"), two.live.value.map { it.text() }.toSet(), "only the new conversation's pushes land")
        assertEquals(listOf("First"), one.live.value.map { it.text() }, "the closed presentation stopped following")
        assertNotNull(two)
        two.close()
    }
}
