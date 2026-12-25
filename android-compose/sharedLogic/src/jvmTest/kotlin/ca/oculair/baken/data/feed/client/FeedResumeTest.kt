package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.controller.node.iroh.feed.Conv
import ca.oculair.baken.data.controller.node.iroh.feed.Ids
import ca.oculair.baken.data.controller.node.iroh.feed.RouterFeedHost
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedCursor
import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.feed.wire.FeedPage
import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.api.ChannelTurnEventTap
import ca.oculair.baken.data.transport.api.HostTurnRecord
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.numberOrNull
import kotlinx.coroutines.test.TestScope
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.MessageCreateRequest
import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.InMemoryTimelineStore
import ca.oculair.baken.data.timeline.TimelinePageProgress
import ca.oculair.baken.data.timeline.TimelineRemotePageRequest
import ca.oculair.baken.data.timeline.TimelineRemotePageResult
import ca.oculair.baken.data.timeline.TimelineStreamFrame
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.flow.Flow
import ca.oculair.baken.data.timeline.RecordingPresenter
import ca.oculair.baken.data.timeline.TimelineRemotePageAdapter
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.model.AssistantMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class FeedResumeTest : ca.oculair.baken.util.TelemetryRecordingTest() {
    private val conv = Conv.default
    private val conversationId = conv.conversation

    private fun text(turn: String, message: String, content: String, seq: Int) = FeedDelta(
        1, seq.toLong(), ConversationFeedWire.KIND_STREAM_DELTA, turn,
        buildJsonObject {
            put("message_type", "assistant_message")
            put("id", "srv-$message")
            put("logical_message_id", message)
            put("turn_id", turn)
            put("content", content)
            put("text_seq", seq)
        },
    )

    private var sequence = 0
    private var session: HeldFeeds? = null
    private inner class Journal(
        device: FeedLink,
        override val backend: String?,
        override val feeds: HeldFeeds,
    ) : FeedLink by device, FeedBackend {
        val ledger = LedgerPages()
        val log = MutableList(1200) { text("cm-1", "lm-1", "Hello", it + 1) }
        val offsets = mutableListOf<Int>()
        var delivered = 0
        var active = 0
        var refusal: String? = null
        var reset: String? = null
        val reports = mutableListOf<HostTurnRecord>()
        val tap = ChannelTurnEventTap(logicalRun = { RunId("run") }, abort = { _, _, _ -> error("unexpected stop") })
            .also { tap -> tap.observeHostTurns { reports += it } }
        override val pushes = kotlinx.coroutines.flow.flow<kotlinx.serialization.json.JsonObject> {
            active++
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                active--
            }
        }

        override suspend fun call(method: String, params: kotlinx.serialization.json.JsonObject): FeedReply {
            val offset = params["from"]?.jsonObject?.get("seq")?.jsonPrimitive?.content?.toInt() ?: 0
            offsets += offset
            kotlinx.coroutines.delay(5000)
            refusal?.let { return FeedReply(false, error = it) }
            val from = if (reset == null) offset else 0
            val end = minOf(from + 200, log.size)
            val page = FeedPage(
                mode = if (from == 0) "snapshot" else "replay", resyncReason = reset,
                cursor = FeedCursor(1, end.toLong()), baseSeq = 1, headSeq = log.size.toLong(), hasMore = end < log.size,
                entries = log.subList(from, end),
            )
            reset = null
            delivered += page.entries.size
            return FeedReply(true, LettaJson.wire.encodeToJsonElement(FeedPage.serializer(), page))
        }
    }

    private fun TestScope.host(key: String? = "host-${sequence++}"): Journal {
        val feeds = session ?: HeldFeeds(backgroundScope).also { session = it }
        return Journal(RouterFeedHost(backgroundScope).device("phone"), key, feeds)
    }

    private suspend fun TestScope.open(link: Journal, agent: AgentId = Ids.agent): CanonicalTimelinePresentation {
        val coordinator = CanonicalTimelineCoordinator(InMemoryTimelineStore(), link.ledger)
        val owner = coordinator.acquire(TimelineScope("backend", conversationId.value, agent.value))
        val rows = checkNotNull(FeedTimelineSource.rowsFor(link, agent, conversationId, link.tap))
        return CanonicalTimelinePresentation.open(coordinator, owner, backgroundScope, feed = rows).also { runCurrent() }
    }

    private fun TestScope.tick(ms: Long = 5000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private suspend fun TestScope.prime(link: Journal) {
        val first = open(link)
        tick(30000)
        assertTrue(first.live.value.isNotEmpty())
        first.close()
        runCurrent()
        link.offsets.clear()
        link.delivered = 0
        link.reports.clear()
    }

    @Test
    fun reopenSkipsReplay() = runTest {
        val link = host()
        prime(link)
        for (held in listOf(true, false)) {
            if (!held) link.feeds.clear()
            val start = testScheduler.currentTime
            val view = open(link)
            if (!held) {
                tick(29999)
                assertTrue(view.live.value.isEmpty())
                tick(1)
            }
            assertTrue(view.live.value.isNotEmpty())
            val ms = testScheduler.currentTime - start
            if (held) tick()
            assertEquals(if (held) 1 else 6, link.offsets.size)
            assertEquals(if (held) 0 else 1200, link.delivered)
            println("held=$held first_rows_ms=$ms requests=${link.offsets.size} entries=${link.delivered}")
            view.close()
            runCurrent()
            link.offsets.clear()
            link.delivered = 0
        }
    }

    @Test
    fun resetReasonsReplaceRows() = runTest {
        for (reason in listOf("epoch_changed", "behind_horizon", "ahead_of_head")) {
            val link = host()
            prime(link)
            link.reset = reason
            link.log.clear()
            link.log += text("new", "new", reason, 1)
            val view = open(link)
            tick()
            assertEquals(listOf(reason), view.live.value.flatMap { it.messagesInOrder() }.map { it.content })
            view.close()
            runCurrent()
        }
    }

    @Test
    fun refusalAndRevocation() = runTest {
        val link = host()
        prime(link)
        for (error in listOf("unavailable", "timeout", "forbidden")) {
            link.refusal = error
            val view = open(link)
            assertTrue(view.live.value.isNotEmpty())
            tick()
            assertEquals(error == "forbidden", view.live.value.isEmpty())
            view.close()
            runCurrent()
        }
        link.refusal = null
        val fresh = open(link)
        assertTrue(fresh.live.value.isEmpty())
        assertEquals(0, link.offsets.last())
        fresh.close()
    }

    @Test
    fun backendAndAgentIsolationAcrossReplacement() = runTest {
        val link = host()
        prime(link)
        val other = open(host())
        assertTrue(other.live.value.isEmpty())
        other.close()
        val second = open(link, AgentId("agent-other"))
        assertTrue(second.live.value.isEmpty())
        second.close()
        runCurrent()
        val restored = open(host(link.backend))
        assertTrue(restored.live.value.isNotEmpty())
        restored.close()
        runCurrent()
        ca.oculair.baken.data.platform.MemoryPressure.emit(ca.oculair.baken.data.platform.MemoryPressureLevel.CRITICAL)
        runCurrent()
        val cold = open(link)
        assertTrue(cold.live.value.isEmpty())
        cold.close()
    }

    @Test
    fun transportReplacementSharesOnlyWithinSession() = runTest {
        val initial = host()
        prime(initial)
        val replaced = open(host(initial.backend))
        assertTrue(replaced.live.value.isNotEmpty(), "a replacement channel uses the session image")
        replaced.close()
        runCurrent()
        session = HeldFeeds(backgroundScope)
        val fresh = open(host(initial.backend))
        assertTrue(fresh.live.value.isEmpty(), "same backend in another session must not inherit rows")
        fresh.close()
        val unknown = host(null)
        prime(unknown)
        val missing = open(unknown)
        assertTrue(missing.live.value.isEmpty(), "no cache without host identity")
        missing.close()
    }

    @Test
    fun quickSwitchAndEarlyClose() = runTest {
        val link = host()
        prime(link)
        repeat(2) {
            val view = open(link)
            assertEquals(1, link.active)
            view.close()
            runCurrent()
            assertEquals(0, link.active)
        }
        val events = Telemetry.snapshot().filter { it.name == "feed.open" }
        assertEquals(2, events.count { it.attrs["caught_up_ms"]?.numberOrNull?.toLong() == -1L })
        val next = open(link)
        assertEquals(1, link.active)
        assertTrue(next.live.value.isNotEmpty())
        next.close()
        runCurrent()
        val switched = open(host())
        tick()
        assertTrue(switched.live.value.isEmpty())
        assertEquals(0, link.active)
        switched.close()
    }

    @Test
    fun approvalAndStopStayHiddenAcrossFailureAndPartialReplay() = runTest {
        val link = host()
        link.log[1199] = approval()
        val first = open(link)
        tick(30000)
        assertTrue(first.hasApproval())
        assertTrue(link.reports.isNotEmpty())
        first.close()
        runCurrent()
        link.reports.clear()
        link.refusal = "unavailable"
        val waiting = open(link)
        tick()
        assertTrue(!waiting.hasApproval() && link.reports.isEmpty())
        waiting.close()
        runCurrent()
        link.refusal = null
        repeat(200) { link.log += text("next", "next", "new", 1201 + it) }
        link.log += FeedDelta(1, 1401, ConversationFeedWire.KIND_TURN_CLOSED, "tool", buildJsonObject {
            put("terminal_observed", true)
        })
        val view = open(link)
        assertTrue(!view.hasApproval())
        tick()
        assertTrue(!view.hasApproval(), "approval visible before the last page")
        assertTrue(link.reports.isEmpty(), "turn reported before the last page")
        tick()
        assertMatchesFresh(view, link)
        assertTrue(link.reports.isEmpty(), "terminal turn reported as running: ${link.reports}")
        assertTrue(view.live.value.flatMap { it.messagesInOrder() }.any { it.content.contains("new") })
        view.close()
    }

    @Test
    fun editsAndNewRowsWhileAway() = runTest {
        val link = host()
        prime(link)
        link.log += text("cm-1", "lm-1", "intermediate", 1201)
        link.log += text("cm-1", "lm-1", "final", 1202)
        link.log += text("second", "second", "another", 1203)
        val view = open(link)
        tick()
        assertEquals(listOf(1200), link.offsets)
        assertEquals(3, link.delivered)
        val visible = view.live.value.flatMap { it.messagesInOrder() }.joinToString { it.content }
        assertTrue("final" in visible && "another" in visible)
        view.close()
    }

    @Test
    fun countEvictsLeastRecentlyUsed() = runTest {
        val links = List(9) { host() }
        for (link in links) {
            link.log.subList(1, link.log.size).clear()
            prime(link)
        }
        val evicted = open(links.first())
        assertTrue(evicted.live.value.isEmpty())
        evicted.close()
        val recent = open(links.last())
        assertTrue(recent.live.value.isNotEmpty())
        recent.close()
    }

    private fun CanonicalTimelinePresentation.snapshotRows() = live.value.map { row ->
        row.messagesInOrder().map { Triple(it.id, it.content, it.approvalRequest) }
    }

    private suspend fun TestScope.assertMatchesFresh(view: CanonicalTimelinePresentation, link: Journal) {
        val cold = host()
        cold.log.clear()
        cold.log.addAll(link.log)
        val baseline = open(cold)
        tick(5000L * ((cold.log.size + 199) / 200))
        assertEquals(baseline.hasApproval(), view.hasApproval(), "approval differs from full replay")
        assertEquals(cold.reports, link.reports, "turn reports differ from full replay")
        assertEquals(baseline.snapshotRows(), view.snapshotRows(), "ordered rows differ from full replay")
        baseline.close()
        runCurrent()
    }

    @Test
    fun randomReopenMatchesFreshReplay() = runTest {
        val random = kotlin.random.Random(714)
        repeat(16) {
            val link = host()
            val size = random.nextInt(220, 480)
            val split = random.nextInt(1, size)
            val pending = random.nextInt(1, size)
            val closed = random.nextInt(pending + 1, size + 2)
            val journal = (1..size).map { index ->
                when (index) {
                    pending -> approval().copy(seq = index.toLong())
                    closed -> FeedDelta(1, index.toLong(), ConversationFeedWire.KIND_TURN_CLOSED, "tool", buildJsonObject {
                        put("terminal_observed", true)
                    })
                    else -> {
                        val id = random.nextInt(10)
                        text("turn-$id", "message-$id", "value-${random.nextInt()}", index)
                    }
                }
            }
            link.log.clear()
            link.log.addAll(journal.take(split))
            prime(link)
            link.log.addAll(journal.drop(split))
            val resumed = open(link)
            tick(15000)
            assertEquals(split, link.offsets.first())
            assertMatchesFresh(resumed, link)
            resumed.close()
            runCurrent()
        }
    }

    private fun CanonicalTimelinePresentation.hasApproval() =
        live.value.flatMap { it.messagesInOrder() }.any { it.approvalRequest != null }

    private fun approval() = FeedDelta(1, 1200, ConversationFeedWire.KIND_STREAM_DELTA, "tool", buildJsonObject {
        put("message_type", "approval_request_message")
        put("id", "approval-x")
        put("logical_message_id", "tc-x")
        put("run_id", "run-tool")
        put("turn_id", "tool")
        put("tool_call", buildJsonObject {
            put("tool_call_id", "x")
            put("name", "Bash")
            put("arguments", "{}")
        })
    })
    private suspend fun TestScope.withArchive(link: Journal): Pair<CanonicalTimelinePresentation, () -> List<String>> {
        val view = open(link)
        val presenter = RecordingPresenter<CanonicalTimelinePresentation.Row>(backgroundScope.coroutineContext)
        backgroundScope.launch { view.settled.collectLatest(presenter::collectFrom) }
        runCurrent()
        return view to {
            (view.live.value + presenter.snapshot().items.map { it.item }).flatMap { it.messagesInOrder() }.map { it.content }
        }
    }

    @Test
    fun forbiddenClearsLoadedArchive() = runTest {
        val link = host()
        prime(link)
        link.ledger.history = listOf("older")
        link.refusal = "forbidden"
        val (view, visible) = withArchive(link)
        assertTrue("older" in visible())
        tick()
        assertTrue(visible().isEmpty(), "revocation must also remove already loaded pages")
        assertEquals(1, link.ledger.requests.size, "do not start a replacement archive on revocation")
        view.close()
    }

    @Test
    fun replacementReanchorsArchive() = runTest {
        for (reason in listOf("behind_horizon", "epoch_changed")) {
            val link = host()
            prime(link)
            link.ledger.history = listOf("older")
            link.reset = reason
            link.log.clear()
            link.log += text("later", "later", "later", 1)
            val (view, visible) = withArchive(link)
            assertEquals(listOf("Hello", "older"), visible())
            link.ledger.history = listOf("older", "Hello")
            tick()
            assertEquals(listOf("later", "Hello", "older"), visible(), reason)
            assertEquals(2, link.ledger.requests.distinct().size, "new snapshot must move the before cursor")
            view.close()
            runCurrent()
        }
    }

    @Test
    fun deltaAndReplyKeepArchivePosition() = runTest {
        val link = host()
        prime(link)
        link.ledger.history = listOf("older")
        link.log += text("cm-1", "lm-1", "edited", 1201)
        link.log += text("next", "next", "reply", 1202)
        val (view, visible) = withArchive(link)
        val pages = checkNotNull(view.feedFrame?.value).settled
        val position = "older" to 14
        view.viewport = position
        tick()
        assertTrue(pages === view.feedFrame?.value?.settled, "ordinary replay must keep the pager")
        assertEquals(position, view.viewport)
        assertEquals(1, link.ledger.requests.size)
        assertTrue("older" in visible())
        view.close()
    }

    private class LedgerPages : TimelineTransport {
        var history = emptyList<String>()
        val requests = mutableListOf<TimelineContinuation?>()

        override suspend fun listConversationMessagePage(
            request: TimelineRemotePageRequest,
            progress: TimelinePageProgress?,
        ): TimelineRemotePageResult {
            requests += request.continuation
            val messages = history.mapIndexed { index, text -> AssistantMessage("history-$index", JsonPrimitive(text)) }
            return TimelineRemotePageAdapter.fromMessages(request, messages, false)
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

}
