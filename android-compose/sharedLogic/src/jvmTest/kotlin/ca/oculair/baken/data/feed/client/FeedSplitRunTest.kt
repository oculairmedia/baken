package ca.oculair.baken.data.feed.client

import androidx.paging.PagingSource
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.controller.node.iroh.feed.Conv
import ca.oculair.baken.data.controller.node.iroh.feed.Delta
import ca.oculair.baken.data.controller.node.iroh.feed.Ending
import ca.oculair.baken.data.controller.node.iroh.feed.FeedRetention
import ca.oculair.baken.data.controller.node.iroh.feed.RouterFeedHost
import ca.oculair.baken.data.controller.node.iroh.feed.TurnName
import ca.oculair.baken.data.controller.node.iroh.feed.TurnScript
import ca.oculair.baken.data.controller.node.iroh.feed.append
import ca.oculair.baken.data.controller.node.iroh.feed.pageOf
import ca.oculair.baken.data.controller.node.iroh.feed.writerFor
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineEngineSelection
import ca.oculair.baken.data.timeline.TimelinePageBudget
import ca.oculair.baken.data.timeline.TimelinePageProgress
import ca.oculair.baken.data.timeline.TimelineRemotePageAdapter
import ca.oculair.baken.data.timeline.TimelineRemotePageRequest
import ca.oculair.baken.data.timeline.TimelineRemotePageResult
import ca.oculair.baken.data.timeline.TimelineSelectionGeneration
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.feedArchiveSource
import ca.oculair.baken.data.timeline.presentation.RoutedFeedRows
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.data.timeline.unexpectedTimelineTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class FeedSplitRunTest {
    private val conv = Conv.default

    @Test
    fun onlyVisibleRun() = runTest {
        assertEquals(2, recover(another = false))
    }

    @Test
    fun oldestVisibleRun() = runTest {
        assertEquals(4, recover(another = true))
    }

    @Test
    fun undatedPromptAndToolKeepTheirPositionsAndTimes() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("phone")
        val prompt = event("user_message", "prompt") {
            put("otid", "cm-main")
            put("content", "Count")
        }
        val call = event("tool_call_message", "call") {
            put("tool_call", buildJsonObject {
                put("tool_call_id", "count")
                put("name", "Count")
                put("arguments", "{}")
            })
        }
        host.write(conv, TurnScript(TurnName("cm-main"), listOf(prompt, call), Ending.Terminal))
        val source = FeedTimelineSource(phone, conv.agent, conv.conversation, backgroundScope)
        source.start()
        advanceTimeBy(100)
        val before = source.rows.value
        assertEquals(2, before.size)
        assertTrue(before.first().messagesInOrder().any { !it.toolCalls.isNullOrEmpty() })
        phone.cut()
        runCurrent()
        host.restart()
        phone.restore()
        advanceTimeBy(100)
        assertEquals(host.journal.epoch, source.cursor?.epoch)
        assertEquals(before, source.rows.value)
        before.forEachIndexed { index, row -> assertSame(row, source.rows.value[index]) }
    }

    @Test
    fun richerToolCallKeepsItsTimeAcrossHeldReopen() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("held")
        val link = object : FeedLink by phone, FeedBackend {
            override val feeds = HeldFeeds(backgroundScope)
            override val backend = "host"
        }
        val writer = host.journal.writerFor(conv, TurnName("cm-main"))
        writer.append(prompt("main"))
        writer.append(call("{}"))
        val factory = checkNotNull(FeedTimelineSource.rowsFor(link, conv.agent, conv.conversation))
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val first = factory(firstScope)
        advanceTimeBy(100)
        val shown = checkNotNull(first.value).first().messagesInOrder().single().timestamp
        writer.append(call("{\"count\":42}"))
        writer.close(true)
        advanceTimeBy(100)
        val complete = checkNotNull(first.value).first()
        val message = complete.messagesInOrder().single()
        assertTrue(checkNotNull(message.toolCalls).single().arguments.contains("42"))
        assertEquals(shown, message.timestamp)
        firstScope.cancel()
        runCurrent()
        host.restart()
        val reopened = factory(backgroundScope)
        assertSame(complete, checkNotNull(reopened.value).first())
        val reads = host.reads.size
        advanceTimeBy(100)
        assertTrue(host.reads.size > reads)
        assertSame(complete, checkNotNull(reopened.value).first())
    }

    private fun call(arguments: String) = event("tool_call_message", "tool") {
        put("tool_call", buildJsonObject {
            put("tool_call_id", "count")
            put("name", "Count")
            put("arguments", arguments)
        })
    }

    private suspend fun TestScope.recover(another: Boolean): Int {
        val retention = FeedRetention(maxEntriesPerConversation = if (another) 16 else 12)
        val host = RouterFeedHost(backgroundScope, retention = retention)
        val phone = host.device("phone")
        val run = host.journal.writerFor(conv, TurnName("cm-main"))
        run.append(prompt("main"))
        run.append(event("reasoning_message", "think") { put("reasoning", "plan") })
        repeat(2) { index ->
            run.append(event("tool_call_message", "call-$index") {
                put("tool_call", buildJsonObject {
                    put("tool_call_id", "probe-$index")
                    put("name", "Count")
                    put("arguments", "{}")
                })
            })
            run.append(event("tool_return_message", "result-$index") {
                put("tool_call_id", "probe-$index")
                put("status", "success")
                put("tool_return", "receipt-$index")
            })
        }
        run.append(event("assistant_message", "one") { put("content", "first") })
        run.append(event("assistant_message", "two") { put("content", "second") })
        if (another) host.reply("next")
        val source = FeedTimelineSource(phone, conv.agent, conv.conversation, backgroundScope)
        source.start()
        advanceTimeBy(100)
        val before = source.rows.value
        val messages = before[before.lastIndex - 1].messagesInOrder()
        assertTrue(messages.any { it.isReasoning })
        assertEquals(listOf("receipt-0", "receipt-1"), messages.flatMap { it.toolCalls.orEmpty() }.map { it.result })
        val generation = (source.presented.value as RoutedFeedRows<*>).generation
        phone.cut()
        runCurrent()
        host.reply("late")
        run.close(true)
        host.restart()
        val snapshot = host.journal.pageOf(conv, source.cursor)
        assertTrue(snapshot.baseSeq > 0 && snapshot.entries.first().turn == "cm-main")
        phone.restore()
        advanceTimeBy(100)
        val after = source.rows.value
        assertEquals(before.size + 2, after.size)
        assertEquals(messages, after[after.lastIndex - 1].messagesInOrder())
        before.forEachIndexed { index, row -> assertSame(row, after[index + 2]) }
        assertSame(generation, (source.presented.value as RoutedFeedRows<*>).generation)
        checkArchive(after)
        return before.size
    }

    private suspend fun checkArchive(rows: List<ChatRenderItem>) {
        val selection = TimelineEngineSelection(
            TimelineScope("backend", conv.conversation.value, conv.agent.value), TimelineSelectionGeneration(1L), null,
        )
        val transport = object : TimelineTransport by unexpectedTimelineTransport() {
            override suspend fun listConversationMessagePage(
                request: TimelineRemotePageRequest,
                progress: TimelinePageProgress?,
            ): TimelineRemotePageResult {
                val before = request.continuation as TimelineContinuation.Before
                assertEquals(rows.last().messagesInOrder().first().id.removeSuffix(":REASONING"), before.messageId.value)
                val older = AssistantMessage("older", JsonPrimitive("past"))
                return TimelineRemotePageAdapter.fromMessages(request, listOf(older), false)
            }
        }
        val archive = feedArchiveSource(selection, transport, TimelinePageBudget(8, 65536), rows)
        val page = archive.load(PagingSource.LoadParams.Refresh(null, 8, false)) as PagingSource.LoadResult.Page
        assertEquals("past", page.data.single().item.messagesInOrder().single().content)
    }

    private fun RouterFeedHost.reply(name: String) {
        val delta = event("assistant_message", name, name) { put("content", name) }
        write(conv, TurnScript(TurnName("cm-$name"), listOf(prompt(name), delta), Ending.Terminal))
    }

    private fun prompt(name: String) = event("user_message", "question-$name", name) {
        put("otid", "cm-$name")
        put("content", "question-$name")
    }

    private fun event(type: String, id: String, run: String = "main", fields: JsonObjectBuilder.() -> Unit) =
        Delta(buildJsonObject {
            put("message_type", type)
            if (type != "tool_call_message" && type != "user_message") put("date", "2026-01-01T00:00:00Z")
            put("id", "srv-$id")
            put("logical_message_id", "lm-$id")
            put("turn_id", "cm-$run")
            put("run_id", "run-$run")
            fields()
        }.toString())
}
