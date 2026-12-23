package ca.oculair.baken.data.feed.client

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
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedDeltaFrame
import ca.oculair.baken.data.feed.wire.FeedPage
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.api.ChannelTurnEventTap
import ca.oculair.baken.data.transport.api.HostTurnRecord
import ca.oculair.baken.data.transport.api.HostTurnState
import ca.oculair.baken.runtime.RunId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** Recovery across a real feed journal, subscription route, viewer registry and coalescing pusher. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedRecoveryTest {
    private val conv = Conv.default
    private val conversationId = conv.conversation
    private val running = HostTurnRecord(conv.agent, conversationId, RunId("cm-tool"), RunId("run-tool"), HostTurnState.Open)

    private fun TestScope.settle() {
        advanceTimeBy(100)
        runCurrent()
    }

    private fun FeedTimelineSource.contents() = rows.value.flatMap { it.messagesInOrder() }.map { it.content }

    private fun RouterFeedHost.reply(number: Int) {
        val turn = "cm-$number"
        val answer = stamped("assistant_message", "lm-$number", number.toString()) { put("content", "reply-$number") }
        write(conv, TurnScript(TurnName(turn), listOf(answer, Delta.stopReason()), Ending.Terminal))
    }

    @Test
    fun disconnectedReadAndQueuedPushCannotPublishIntoARefusedReplacement() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("phone")
        host.reply(1)
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val link = object : FeedLink by phone {
            override suspend fun call(method: String, params: JsonObject): FeedReply {
                if (++reads > 1) return FeedReply(false, error = "forbidden: conversation out of authorized scope")
                val pending = phone.call(method, params)
                release.await()
                return pending
            }
        }
        val delivered = mutableListOf<LettaMessage>()
        val source = FeedTimelineSource(link, conv.agent, conversationId, backgroundScope) { delivered += it }
        source.start()
        runCurrent()
        host.reply(2)
        settle()
        assertTrue(phone.received.isNotEmpty())
        phone.cut()
        runCurrent()
        phone.restore()
        runCurrent()
        assertEquals(2, reads, "the replacement must read without waiting for the first RPC to return")
        release.complete(Unit)
        settle()

        assertEquals(2, reads)
        assertNull(source.cursor)
        assertTrue(checkNotNull(source.presented.value).isEmpty())
        advanceTimeBy(10_000)
        assertEquals(2, reads, "a permanent refusal must not retry")
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun timedOutReadKeepsTheViewerUntilThePublicationPush() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("phone")
        val release = java.util.concurrent.CountDownLatch(1)
        val published = CompletableDeferred<Unit>()
        val pushed = host.journal.onAppended
        host.journal.onAppended = { key, after ->
            pushed(key, after)
            published.complete(Unit)
        }
        host.journal.historyWaitMs = 1_100
        host.journal.settledPrefix = {
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            listOf(stamped("assistant_message", "history", "1") { put("content", "settled") }.json.let {
                kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject
            })
        }
        val link = object : FeedLink by phone {
            override suspend fun call(method: String, params: JsonObject): FeedReply {
                val reply = phone.call(method, params)
                return if (reply.success) reply else FeedReply(false, error = "explicit refusal without timer retry")
            }
        }
        val source = FeedTimelineSource(link, conv.agent, conversationId, backgroundScope)
        try {
            source.start()
            runCurrent()
            assertTrue(!phone.call("unknown.test", JsonObject(emptyMap())).success)
            assertNull(source.presented.value)
            advanceTimeBy(1_101)
            runCurrent()
            assertTrue(checkNotNull(source.presented.value).isEmpty())
            advanceTimeBy(10_000)
            assertEquals(1, host.reads.size)
            release.countDown()
            published.await()
            settle()
            assertTrue(phone.received.isNotEmpty())
            assertEquals(2, host.reads.size)
            assertEquals(listOf("settled"), source.contents())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun refusedFirstReadRetriesWithoutReconnectingAndStopsOnDisconnect() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("phone")
        host.reply(1)
        var reads = 0
        val link = object : FeedLink by phone {
            override suspend fun call(method: String, params: JsonObject): FeedReply {
                if (++reads == 1) return FeedReply(false, error = "unavailable: the host could not load feed history")
                return phone.call(method, params)
            }
        }
        val source = FeedTimelineSource(link, conv.agent, conversationId, backgroundScope)
        source.start()
        runCurrent()
        assertNull(source.presented.value)
        advanceTimeBy(251)
        runCurrent()
        assertEquals(2, reads)
        assertTrue(checkNotNull(source.presented.value).isNotEmpty())
        phone.cut()
        advanceTimeBy(10_000)
        assertEquals(2, reads)
    }

    @Test
    fun aCursorBelowRetentionReplacesTheRowsAndAppliesOnlyTheFreshTailOfAnOverlappingPush() = runTest {
        // Four entries per turn. Adding the fourth turn compacts the first two out of this journal.
        val host = RouterFeedHost(backgroundScope, retention = FeedRetention(maxEntriesPerConversation = 13))
        host.reply(1)
        val phone = host.device("phone")
        val release = CompletableDeferred<Unit>()
        val pages = mutableListOf<FeedPage>()
        val slowLink = object : FeedLink by phone {
            override suspend fun call(method: String, params: JsonObject): FeedReply {
                val reply = phone.call(method, params)
                val page = LettaJson.wire.decodeFromJsonElement(FeedPage.serializer(), checkNotNull(reply.result))
                pages += page
                if (page.resyncReason == ConversationFeedWire.RESYNC_BEHIND_HORIZON) release.await()
                return reply
            }
        }
        val delivered = mutableListOf<LettaMessage>()
        val source = FeedTimelineSource(slowLink, conv.agent, conversationId, backgroundScope) { delivered += it }
        source.start()
        settle()
        val held = checkNotNull(source.cursor)
        assertEquals(listOf("reply-1"), source.contents())

        phone.cut()
        runCurrent()
        host.reply(2)
        host.reply(3)
        settle()

        // Reconnect inside the fourth turn's push budget, then hold the actual snapshot reply in transit.
        host.reply(4)
        phone.restore()
        runCurrent()
        val snapshot = pages.last()
        val from = host.reads.last().getValue(ConversationFeedWire.FROM).jsonObject
        assertEquals(held.seq, from.getValue(ConversationFeedWire.SEQ).jsonPrimitive.long)
        assertEquals(ConversationFeedWire.MODE_SNAPSHOT, snapshot.mode)
        assertEquals(ConversationFeedWire.RESYNC_BEHIND_HORIZON, snapshot.resyncReason)
        assertTrue(snapshot.baseSeq > held.seq)
        host.reply(5)
        settle()

        val frame = LettaJson.wire.decodeFromJsonElement(FeedDeltaFrame.serializer(), phone.received.single())
        assertTrue(frame.afterSeq < snapshot.cursor.seq && frame.seq > snapshot.cursor.seq)
        assertEquals(setOf("cm-4", "cm-5"), frame.entries.map { it.turn }.toSet())
        assertEquals(held, source.cursor)
        release.complete(Unit)
        settle()

        assertEquals(listOf("reply-1", "reply-3", "reply-4", "reply-5"), delivered.map { (it as AssistantMessage).content })
        assertEquals(listOf("reply-3", "reply-4", "reply-5"), source.contents().sorted())
        assertEquals(host.journal.pageOf(conv, null).cursor, source.cursor)
        assertEquals(1L, source.metrics.value.framesApplied)
        assertEquals(2, host.reads.size, "the buffered push advanced the snapshot without another read")
    }

    private fun observe(reports: MutableList<HostTurnRecord>) = ChannelTurnEventTap(
        logicalRun = { running.logicalRunId },
        abort = { _, _, _ -> error("reading a feed must never abort the run") },
    ).also { tap -> tap.observeHostTurns { reports += it } }

    private fun stamped(
        type: String,
        logical: String,
        turn: String = "tool",
        fields: JsonObjectBuilder.() -> Unit,
    ) = Delta(
        buildJsonObject {
            put("message_type", type)
            put("id", "srv-$logical")
            put("logical_message_id", logical)
            put("turn_id", "cm-$turn")
            put("run_id", "run-$turn")
            fields()
        }.toString(),
    )

    private fun toolCall() = stamped("tool_call_message", "tc-probe") {
        put("tool_call", buildJsonObject {
            put("tool_call_id", "probe")
            put("name", "Count")
            put("arguments", "{}")
        })
    }

    private fun toolReturn() = stamped("tool_return_message", "tr-probe") {
        put("tool_call_id", "probe")
        put("status", "success")
        put("tool_return", "receipt-1")
    }

    @Test
    fun reconnectAfterAToolCallReplaysItsReturnAndRealTerminalOnceWithoutResendingTheCall() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("phone")
        val writer = host.journal.writerFor(conv, TurnName(running.logicalRunId.value))
        writer.append(toolCall())
        val reports = mutableListOf<HostTurnRecord>()
        val delivered = mutableListOf<LettaMessage>()
        val source = FeedTimelineSource(phone, conv.agent, conversationId, backgroundScope, turns = observe(reports)) {
            delivered += it
        }
        source.start()
        settle()
        val held = checkNotNull(source.cursor)
        assertEquals(listOf(running), reports)
        assertNull(source.rows.value.flatMap { it.messagesInOrder() }.flatMap { it.toolCalls.orEmpty() }.single().result)
        phone.cut()
        runCurrent()

        writer.append(toolReturn())
        writer.append(stamped("assistant_message", "lm-done") { put("content", "Finished") })
        writer.append(Delta.stopReason())
        writer.close(false) // The observed stop_reason itself must establish the real terminal.
        settle()
        assertEquals(held, source.cursor)
        assertEquals(listOf(running), reports)
        phone.restore()
        settle()

        val recovered = source.rows.value
        val call = recovered.flatMap { it.messagesInOrder() }.flatMap { it.toolCalls.orEmpty() }.single()
        assertEquals("probe", call.toolCallId)
        assertEquals("receipt-1", call.result)
        assertEquals("success", call.status)
        assertEquals(listOf(running, running.copy(state = HostTurnState.Finished)), reports)
        val replay = host.journal.pageOf(conv, held)
        assertEquals(ConversationFeedWire.MODE_REPLAY, replay.mode)
        assertEquals(JsonPrimitive("end_turn"), replay.entries.dropLast(1).last().payload?.get("stop_reason"))
        assertEquals(JsonPrimitive(true), replay.entries.last().payload?.get("terminal_observed"))
        val head = replay.cursor
        assertEquals(head, source.cursor)
        phone.cut()
        runCurrent()
        phone.restore()
        settle()

        // Count raw deliveries as well as projected rows. Row coalescing must not conceal a duplicate call.
        assertEquals(listOf("tc-probe", "tr-probe", "lm-done"), delivered.map { it.logicalMessageId })
        val calls = delivered.filterIsInstance<ToolCallMessage>().flatMap { it.effectiveToolCalls }
        assertEquals("probe", calls.single().effectiveId)
        assertEquals("probe", delivered.filterIsInstance<ToolReturnMessage>().single().toolCallId)
        assertEquals("Finished", delivered.filterIsInstance<AssistantMessage>().single().content)
        assertEquals(recovered, source.rows.value)
        assertEquals(listOf(running, running.copy(state = HostTurnState.Finished)), reports)
        val cursors = host.reads.drop(1).map {
            it.getValue(ConversationFeedWire.FROM).jsonObject.getValue(ConversationFeedWire.SEQ).jsonPrimitive.long
        }
        assertEquals(listOf(held.seq, head.seq), cursors)
        assertEquals(List(3) { ConversationFeedWire.SUBSCRIBE }, phone.methods)
    }

    @Test
    fun aRestartDuringTheCutClosesTheOrphanAsUnobservedWithoutInventingATerminal() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("phone")
        val writer = host.journal.writerFor(conv, TurnName(running.logicalRunId.value))
        writer.append(stamped("assistant_message", "lm-working") { put("content", "Working") })
        val reports = mutableListOf<HostTurnRecord>()
        val source = FeedTimelineSource(phone, conv.agent, conversationId, backgroundScope, turns = observe(reports))
        source.start()
        settle()
        val held = checkNotNull(source.cursor)
        assertEquals(listOf(running), reports)

        phone.cut()
        runCurrent()
        host.restart()
        phone.restore()
        settle()

        val snapshot = host.journal.pageOf(conv, held)
        assertEquals(ConversationFeedWire.RESYNC_EPOCH_CHANGED, snapshot.resyncReason)
        assertEquals(snapshot.cursor, source.cursor)
        val close = snapshot.entries.last()
        assertEquals(ConversationFeedWire.KIND_TURN_CLOSED, close.kind)
        assertEquals(JsonPrimitive(true), close.payload?.get("host_restarted"))
        assertEquals(JsonPrimitive(false), close.payload?.get("terminal_observed"))
        assertEquals(listOf(running, running.copy(state = HostTurnState.Unobserved)), reports)
        assertEquals(listOf("Working"), source.contents())
    }
}
