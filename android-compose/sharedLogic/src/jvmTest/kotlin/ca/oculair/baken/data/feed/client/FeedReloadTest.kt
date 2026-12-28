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
import ca.oculair.baken.data.feed.wire.FeedPage
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.TimelineEngineSelection
import ca.oculair.baken.data.timeline.TimelinePageBudget
import ca.oculair.baken.data.timeline.TimelineSelectionGeneration
import ca.oculair.baken.data.timeline.feedArchive
import ca.oculair.baken.data.timeline.feedFrames
import ca.oculair.baken.data.timeline.presentation.FeedFrame
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.data.timeline.unexpectedTimelineTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private typealias ReloadFrame = FeedFrame<List<ChatRenderItem>, CanonicalTimelinePresentation.Row>

@OptIn(ExperimentalCoroutinesApi::class)
class FeedReloadTest {
    private val conv = Conv.default

    private enum class Fault { Horizon, Restart, Ahead, Interrupted, CompactedAgain }

    @Test fun compacted() = verify(Fault.Horizon)
    @Test fun restarted() = verify(Fault.Restart)
    @Test fun cursorAhead() = verify(Fault.Ahead)
    @Test fun interrupted() = verify(Fault.Interrupted)
    @Test fun compactedBetweenPages() = verify(Fault.CompactedAgain)

    private fun verify(fault: Fault) = runTest {
        val host = RouterFeedHost(backgroundScope, retention = FeedRetention(maxEntriesPerConversation = 24))
        val phone = host.device("phone")
        val link = FaultyLink(host, phone, fault)
        val recording = recordInitialFrames(host, link)
        applyFault(host, phone, link, fault)
        checkRecovery(host, recording, link, fault)
    }

    private inner class FaultyLink(
        private val host: RouterFeedHost,
        private val phone: RouterFeedHost.Device,
        private val fault: Fault,
    ) : FeedLink by phone {
        var recovery = false
        private var page = 0
        val reasons = mutableListOf<String>()

        override suspend fun call(method: String, params: JsonObject): FeedReply {
            // Give even the frame collector time to observe each intermediate publication.
            delay(1)
            if (recovery && ++page == 2) {
                if (fault == Fault.Interrupted) {
                    phone.cut()
                    awaitCancellation()
                }
                if (fault == Fault.CompactedAgain) host.compact(100)
            }
            val request = recoveryRequest(params)
            val reply = phone.call(method, request)
            val result = LettaJson.wire.decodeFromJsonElement(FeedPage.serializer(), checkNotNull(reply.result))
            if (recovery) result.resyncReason?.let { reasons += it }
            return reply
        }

        private fun recoveryRequest(params: JsonObject) = buildJsonObject {
            params.forEach { (key, value) -> put(key, value) }
            put(ConversationFeedWire.LIMIT, 4)
            if (fault == Fault.Ahead && page == 1) {
                put(ConversationFeedWire.FROM, buildJsonObject {
                    put(ConversationFeedWire.EPOCH, host.journal.epoch)
                    put(ConversationFeedWire.SEQ, 1000L)
                })
            }
        }
    }

    private class Recording(
        val source: FeedTimelineSource,
        val frames: List<ReloadFrame?>,
        val before: ReloadFrame,
    )

    private fun TestScope.recordInitialFrames(host: RouterFeedHost, link: FeedLink): Recording {
        (1..3).forEach { host.reply(it) }
        val source = FeedTimelineSource(link, conv.agent, conv.conversation, backgroundScope)
        val frames = mutableListOf<ReloadFrame?>()
        val selection = TimelineEngineSelection(TimelineScope("backend", conv.conversation.value, conv.agent.value),
            TimelineSelectionGeneration(1L), null)
        backgroundScope.launch {
            feedFrames(source.presented, { rows, belongs -> rows.filterNotNull().filter(belongs) }) { initial ->
                feedArchive(selection, unexpectedTimelineTransport(), TimelinePageBudget(8, 65536), initial)
            }.collect { frames += it }
        }
        source.start()
        advanceTimeBy(100)
        val before = checkNotNull(frames.last())
        assertEquals(6, before.live.size)
        frames.clear()
        return Recording(source, frames, before)
    }

    private fun TestScope.applyFault(
        host: RouterFeedHost,
        phone: RouterFeedHost.Device,
        link: FaultyLink,
        fault: Fault,
    ) {
        phone.cut()
        runCurrent()
        link.recovery = true
        when (fault) {
            Fault.Horizon -> host.compact(0)
            Fault.Ahead -> host.reply(4)
            else -> {
                host.restart()
                host.reply(4)
            }
        }
        advanceTimeBy(100)
        phone.restore()
        advanceTimeBy(100)
        if (fault == Fault.Interrupted) {
            assertTrue(!phone.connected.value)
            phone.restore()
            advanceTimeBy(100)
        }
    }

    private fun checkRecovery(host: RouterFeedHost, recording: Recording, link: FaultyLink, fault: Fault) {
        val before = recording.before
        assertEquals(if (fault == Fault.CompactedAgain) 2 else 1, link.reasons.distinct().size)
        assertEquals(host.journal.pageOf(conv, null).cursor, recording.source.cursor)
        assertEquals(8, checkNotNull(recording.frames.last()).live.size)
        recording.frames.forEach { frame ->
            val current = checkNotNull(frame)
            assertTrue(current.live.size >= before.live.size)
            before.live.forEach { old -> assertSame(old, current.live.single { it.key == old.key }) }
            assertSame(before.settled, current.settled)
        }
    }

    // Force the cursor below base, then journal fresh copies of two known records across the seam.
    private fun RouterFeedHost.compact(offset: Int) {
        repeat(16) { write(conv, TurnScript(TurnName("pad-${offset + it}"), listOf(Delta.stopReason()))) }
        (2..4).forEach { reply(it) }
    }

    private fun RouterFeedHost.reply(number: Int) {
        val turn = "cm-$number"
        val prompt = stamped("user_message", "um-$number", number.toString()) {
            put("otid", turn)
            put("content", "question-$number")
        }
        val answer = stamped("assistant_message", "lm-$number", number.toString()) { put("content", "reply-$number") }
        write(conv, TurnScript(TurnName(turn), listOf(prompt, answer, Delta.stopReason()), Ending.Terminal))
    }

    private fun stamped(
        type: String,
        logical: String,
        turn: String = "tool",
        fields: JsonObjectBuilder.() -> Unit,
    ) = Delta(
        buildJsonObject {
            put("message_type", type)
            put("date", "2026-01-01T00:00:0${turn}Z")
            put("id", "srv-$logical")
            put("logical_message_id", logical)
            put("turn_id", "cm-$turn")
            put("run_id", "run-$turn")
            fields()
        }.toString(),
    )

}
