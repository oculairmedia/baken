package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.ConnectionRegistry
import ca.oculair.baken.data.controller.node.iroh.ConversationViewers
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** The host's live push, behind the real journal, registry and route: when it speaks, to whom, and how much. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedPusherTest {
    private val conv = Conv.default
    private val budget = 16L

    private fun JsonObject.entrySeqs() = getValue("entries").jsonArray.map { it.jsonObject.getValue("seq").jsonPrimitive.long }

    private suspend fun subscribe(device: RouterFeedHost.Device, conversation: String = conv.conversation.value) {
        device.call(ConversationFeedWire.SUBSCRIBE, buildJsonObject { put(ConversationFeedWire.CONVERSATION_ID, conversation) })
    }

    @Test
    fun aBurstWithinOneFrameBudgetIsOneFrameNotOnePerWrite() = runTest {
        val host = RouterFeedHost(backgroundScope, frameBudgetMs = budget)
        val phone = host.device("phone").also { subscribe(it) }
        val writer = host.journal.writerFor(conv, TurnName("cm-1"))
        repeat(5) { writer.append(Delta.toolCall(CallId("t$it"))) }

        advanceTimeBy(budget + 1)
        runCurrent()

        assertEquals(1, phone.received.size, "five writes in one budget are one frame")
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), phone.received.single().entrySeqs())
    }

    @Test
    fun aLaterWriteContinuesFromTheHeadTheLastFrameReached() = runTest {
        val host = RouterFeedHost(backgroundScope, frameBudgetMs = budget)
        val phone = host.device("phone").also { subscribe(it) }
        val writer = host.journal.writerFor(conv, TurnName("cm-1"))
        writer.append(Delta.toolCall(CallId("t1")))
        advanceTimeBy(budget + 1)
        runCurrent()
        writer.append(Delta.toolCall(CallId("t2")))
        advanceTimeBy(budget + 1)
        runCurrent()

        val (first, second) = phone.received
        assertEquals(0L, first.getValue("after_seq").jsonPrimitive.long)
        assertEquals(2L, second.getValue("after_seq").jsonPrimitive.long, "the second frame continues where the first ended")
        assertEquals(listOf(3L), second.entrySeqs())
    }

    @Test
    fun aBurstTooLargeForOneFrameBecomesAResyncMarkerAtTheHead() = runTest {
        val host = RouterFeedHost(backgroundScope, frameBudgetMs = budget)
        val phone = host.device("phone").also { subscribe(it) }
        val writer = host.journal.writerFor(conv, TurnName("cm-1"))
        repeat(200) { writer.append(Delta.toolCall(CallId("t$it"))) }

        advanceTimeBy(budget + 1)
        runCurrent()

        val marker = phone.received.single()
        assertTrue(marker.getValue("entries").jsonArray.isEmpty(), "a marker carries no entries")
        assertEquals(201L, marker.getValue("seq").jsonPrimitive.long)
        assertEquals(201L, marker.getValue("after_seq").jsonPrimitive.long, "after_seq at the head: any viewer below it resyncs")
    }

    /** A device reading B's feed (another tab, a preview) still gets A's live entries. */
    @Test
    fun aDeviceThatReadsAThenBIsStillPushedA() = runTest {
        val host = RouterFeedHost(backgroundScope, frameBudgetMs = budget)
        val other = Conv.of("conv-2")
        val phone = host.device("phone").also { subscribe(it); subscribe(it, other.conversation.value) }

        host.journal.writerFor(conv, TurnName("cm-1")).append(Delta.toolCall(CallId("t1")))
        advanceTimeBy(budget + 1)
        runCurrent()

        val pushedFor = phone.received.map { it.getValue(ConversationFeedWire.CONVERSATION).jsonPrimitive.content }
        assertEquals(listOf(conv.conversation.value), pushedFor, "the first conversation read is still pushed")
    }

    /** A refused read of B neither follows B nor stops A. */
    @Test
    fun aRefusedReadOfAnotherConversationKeepsThePushesOfTheFirst() = runTest {
        val host = RouterFeedHost(backgroundScope, frameBudgetMs = budget)
        val writer = host.journal.writerFor(conv, TurnName("cm-1")).also { it.append(Delta.toolCall(CallId("t0"))) }
        val phone = host.device("phone", agents = setOf(Ids.agent.value)).also { subscribe(it) }
        val unknown = "conv-unknown"
        val refused = phone.call(ConversationFeedWire.SUBSCRIBE, buildJsonObject { put(ConversationFeedWire.CONVERSATION_ID, unknown) })
        assertTrue(!refused.success, "a scoped peer's read of a conversation with no known owner is refused")

        writer.append(Delta.toolCall(CallId("t1")))
        advanceTimeBy(budget + 1)
        runCurrent()

        assertEquals(1, phone.received.size, "the refused read left the first conversation followed")
        assertTrue(!host.registry.isViewed(ca.oculair.baken.data.model.ConversationId(unknown)), "and did not follow the refused one")
    }

    /** A viewer waiting for slow history stays followed; a peer that may not read the conversation never is. */
    @Test
    fun onlyAnAuthorizedViewerWaitingForHistoryIsPushedItsPublication() = runTest {
        val host = RouterFeedHost(backgroundScope, frameBudgetMs = budget)
        val release = CountDownLatch(1)
        val published = CompletableDeferred<Unit>()
        val push = host.journal.onAppended
        host.journal.onAppended = { key, after -> push(key, after); published.complete(Unit) }
        host.journal.historyWaitMs = 1_000
        host.journal.settledPrefix = {
            check(release.await(10, TimeUnit.SECONDS))
            listOf(buildJsonObject { put("id", "settled"); put("message_type", "assistant_message"); put("content", "secret") })
        }
        val allowed = host.device("allowed", agents = setOf(conv.agent.value))
        val otherAgent = host.device("other-agent", agents = setOf("agent-b"))
        val otherConversation = host.device("other-conversation", conversations = setOf("conv-2"))
        val read = buildJsonObject {
            put(ConversationFeedWire.CONVERSATION_ID, conv.conversation.value)
            put(ConversationFeedWire.AGENT_ID, conv.agent.value)
        }
        try {
            listOf(allowed, otherAgent, otherConversation).forEach { assertTrue(!it.call(ConversationFeedWire.SUBSCRIBE, read).success) }
            assertEquals(setOf("allowed"), host.registry.viewersFor(conv.conversation.value).map { it.connectionId }.toSet())
            release.countDown()
            published.await()
            advanceTimeBy(budget + 1)
            runCurrent()
            assertTrue(allowed.received.isNotEmpty(), "the waiting viewer is told its history is ready")
            assertTrue(otherAgent.received.isEmpty() && otherConversation.received.isEmpty(), "a refused peer hears nothing")
        } finally {
            release.countDown()
        }
    }

    /**
     * Counting a frame as `delivered` once it was merely queued, before (and whatever) its write did, would log frames as
     * delivered to a phone that never received them. Only a completed write is delivered.
     */
    @Test
    fun onlyAFrameWhoseWriteCompletedCountsAsDelivered() = runTest {
        val registry = ConnectionRegistry()
        val journal = FeedJournalStore(Files.createTempDirectory("feed-written")) { 1000 }
        val pusher = FeedPusher(backgroundScope, journal, { registry.viewersFor(it.value) }, registry::isViewed, budget)
        // (viewers, queued, delivered) per push.
        val outcomes = mutableListOf<Triple<Int, Int, Int>>()
        pusher.onPushed = { viewers, queued, delivered -> outcomes += Triple(viewers, queued, delivered) }
        val written = PushViewer("written") { true }
        val failed = PushViewer("failed") { false }
        val wedged = PushViewer("wedged") { kotlinx.coroutines.awaitCancellation() }
        listOf(written, failed, wedged).forEach { registry.register(conv.conversation.value, it) }

        journal.writerFor(conv, TurnName("cm-1")).append(Delta.toolCall(CallId("t1")))
        advanceTimeBy(budget + 1)
        runCurrent()
        assertTrue(outcomes.isEmpty(), "nothing is reported while a write is still running: $outcomes")

        advanceTimeBy(WRITE_TIMEOUT_MS + 1)
        runCurrent()
        assertEquals(listOf(Triple(3, 3, 1)), outcomes, "a failed or timed-out write is not delivered")
        assertEquals(1, written.attempts)
    }

    /** A feed viewer whose writes [write] decides. */
    private class PushViewer(override val connectionId: String, private val write: suspend () -> Boolean) :
        ca.oculair.baken.data.controller.node.iroh.ViewerHandle {
        var attempts = 0

        override suspend fun writeFrame(frame: String): Boolean {
            attempts += 1
            return write()
        }

        override fun receivesFeedPushes(): Boolean = true

        override fun adminContext() = ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext(
            authenticated = true,
            grantedCapabilities = ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities.CHAT_ROLE,
        )
    }

    @Test
    fun aConversationNobodyViewsCostsNoWorkAtAll() = runTest {
        val journal = FeedJournalStore(Files.createTempDirectory("feed-idle")) { 1000 }
        var asked = 0
        val viewers: ConversationViewers = { asked += 1; emptySet() }
        FeedPusher(backgroundScope, journal, viewers, ConnectionRegistry()::isViewed, budget)

        val writer = journal.writerFor(conv, TurnName("cm-1"))
        repeat(20) { writer.append(Delta.toolCall(CallId("t$it"))) }
        advanceTimeBy(10 * budget)
        runCurrent()

        assertEquals(0, asked, "with no viewer the pusher never even looks one up, and schedules no frame")
    }
}

private const val WRITE_TIMEOUT_MS = 5_000L
