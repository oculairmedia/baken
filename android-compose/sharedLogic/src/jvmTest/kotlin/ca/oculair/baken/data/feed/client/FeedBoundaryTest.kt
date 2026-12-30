package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.controller.node.iroh.feed.Conv
import ca.oculair.baken.data.controller.node.iroh.feed.Delta
import ca.oculair.baken.data.controller.node.iroh.feed.Ending
import ca.oculair.baken.data.controller.node.iroh.feed.FeedRetention
import ca.oculair.baken.data.controller.node.iroh.feed.RouterFeedHost
import ca.oculair.baken.data.controller.node.iroh.feed.TurnName
import ca.oculair.baken.data.controller.node.iroh.feed.TurnScript
import ca.oculair.baken.data.controller.node.iroh.feed.pageOf
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.RecordingPresenter
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineEngineSelection
import ca.oculair.baken.data.timeline.TimelineMutation
import ca.oculair.baken.data.timeline.TimelinePageBudget
import ca.oculair.baken.data.timeline.TimelinePageProgress
import ca.oculair.baken.data.timeline.TimelineReducerState
import ca.oculair.baken.data.timeline.TimelineRemotePageAdapter
import ca.oculair.baken.data.timeline.TimelineRemotePageRequest
import ca.oculair.baken.data.timeline.TimelineRemotePageResult
import ca.oculair.baken.data.timeline.TimelineSelectionGeneration
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.feedArchive
import ca.oculair.baken.data.timeline.feedFrames
import ca.oculair.baken.data.timeline.feedItems
import ca.oculair.baken.data.timeline.presentation.FeedFrame
import ca.oculair.baken.data.timeline.reduceProductionMutation
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.data.timeline.unexpectedTimelineTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class FeedBoundaryTest {
    private val conv = Conv.default
    private val selection = TimelineEngineSelection(
        TimelineScope("backend", conv.conversation.value, conv.agent.value), TimelineSelectionGeneration(1L), null,
    )

    @Test
    fun disjointSnapshotChangesArchiveExactlyOnce() = runTest {
        assertEquals((19 downTo 1).toList(), recover(shared = false))
    }

    @Test
    fun oneSharedKeyDoesNotResurrectRewrittenHistory() = runTest {
        assertEquals(listOf(21, 20, 3), recover(shared = true))
    }

    private suspend fun TestScope.recover(shared: Boolean): List<Int> {
        val host = RouterFeedHost(backgroundScope, retention = FeedRetention(maxEntriesPerConversation = 24))
        val phone = host.device("phone")
        val link = object : FeedLink by phone {
            override suspend fun call(method: String, params: JsonObject): FeedReply {
                delay(1)
                return phone.call(method, JsonObject(params + (ConversationFeedWire.LIMIT to JsonPrimitive(4))))
            }
        }
        (1..3).forEach { host.record(it) }
        val source = FeedTimelineSource(link, conv.agent, conv.conversation, backgroundScope)
        val archive = History()
        val frames = mutableListOf<FeedFrame<List<ChatRenderItem>, CanonicalTimelinePresentation.Row>?>()
        backgroundScope.launch {
            feedFrames(source.presented, { rows, accepts -> rows.filterNotNull().filter(accepts) }) { rows ->
                feedArchive(selection, archive, TimelinePageBudget(32, 65536), rows)
            }.collect { frames.add(it) }
        }
        source.start()
        advanceTimeBy(100)
        val old = checkNotNull(frames.last())
        val before = source.metrics.value.publications
        val cursor = checkNotNull(source.cursor)
        frames.clear()
        phone.cut()
        runCurrent()
        (4..19).forEach { host.record(it) }
        if (shared) {
            repeat(12) { host.write(conv, TurnScript(TurnName("padding-$it"), listOf(Delta.stopReason()))) }
            listOf(3, 20, 21).forEach { host.record(it) }
        }
        advanceTimeBy(100)
        val first = host.journal.pageOf(conv, cursor, 4)
        assertTrue(first.baseSeq > cursor.seq && first.hasMore)
        phone.restore()
        advanceTimeBy(100)
        assertEquals(before + 1, source.metrics.value.publications)
        val frame = checkNotNull(frames.single())
        assertTrue(frame.settled !== old.settled)
        val live = frame.live.numbers()
        if (shared) return live
        assertTrue(live.size > 1 && live.last() > 3)
        val presenter = RecordingPresenter<CanonicalTimelinePresentation.Row>(backgroundScope.coroutineContext)
        backgroundScope.launch { frame.settled.collectLatest(presenter::collectFrom) }
        runCurrent()
        assertEquals(frame.live.last().messagesInOrder().first().id, archive.before)
        return live + presenter.snapshot().items.map { it.item }.numbers()
    }

    private class History : TimelineTransport by unexpectedTimelineTransport() {
        var before: String? = null
        override suspend fun listConversationMessagePage(
            request: TimelineRemotePageRequest,
            progress: TimelinePageProgress?,
        ): TimelineRemotePageResult {
            val boundary = (request.continuation as TimelineContinuation.Before).messageId.value
            before = boundary
            val start = boundary.substringAfterLast('-').toInt()
            val messages = (start downTo 1).map {
                val id = if (it == start) boundary else "srv-${it.toString().padStart(2, '0')}"
                AssistantMessage(id, JsonPrimitive("row-$it"), date = dateOf(it))
            }
            return TimelineRemotePageAdapter.fromMessages(request, messages, false)
        }
    }

    private fun List<ChatRenderItem>.numbers() = map {
        it.messagesInOrder().single().content.substringAfterLast('-').toInt()
    }

    private fun RouterFeedHost.record(number: Int) {
        val message = buildJsonObject {
            put("message_type", "assistant_message")
            put("date", dateOf(number))
            put("id", "srv-${number.toString().padStart(2, '0')}")
            put("logical_message_id", "lm-$number")
            put("turn_id", "cm-$number")
            put("content", "row-$number")
        }
        write(conv, TurnScript(TurnName("cm-$number"), listOf(Delta(message.toString()), Delta.stopReason()), Ending.Terminal))
    }

    @Test
    fun carriedHistoryIsChargedAndDropsOnlyItsOldestRows() = runTest {
        val messages = (1..300).map {
            AssistantMessage("s-$it", JsonPrimitive("row-${it.toString().padStart(3, '0')}"), date = dateOf(it))
        }
        val previous = reduceProductionMutation(
            TimelineReducerState(Timeline(conversationId = conv.conversation.value)),
            TimelineMutation.ReconcileSnapshot(1L, messages),
        ).next.feedItems(conv.agent)
        assertEquals(300, previous.size)
        val image = FeedImage(conv.agent, conv.conversation)
        image.rows = image.window.rows(
            previous, previous.take(2), FeedSnapshotFacts(replaced = true, compacted = true),
        )
        val feeds = HeldFeeds(backgroundScope)
        feeds.take("host", conv.agent, conv.conversation).first.release(image)
        assertTrue(image.bytes > image.projector.estimatedBytes())
        assertTrue(image.window.disconnected)
        assertEquals(previous.take(258), image.rows)
    }
}

private fun dateOf(index: Int): String = "2026-01-01T00:00:00.${index.toString().padStart(3, '0')}Z"
