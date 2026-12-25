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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class FeedResumeTest {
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

    @Test
    fun reopenSkipsReplay() = runTest {
        val host = RouterFeedHost(backgroundScope)
        val phone = host.device("phone")
        var requests = 0
        val link = object : FeedLink by phone {
            override suspend fun call(method: String, params: kotlinx.serialization.json.JsonObject): FeedReply {
                requests++
                kotlinx.coroutines.delay(5000)
                val from = params["from"]?.jsonObject?.get("seq")?.jsonPrimitive?.content?.toInt() ?: 0
                val end = minOf(from + 200, 1200)
                val page = FeedPage(
                    mode = if (from == 0) "snapshot" else "replay",
                    cursor = FeedCursor(1, end.toLong()), baseSeq = 1, headSeq = 1200, hasMore = end < 1200,
                    entries = (from + 1..end).map { text("cm-1", "lm-1", "Hello", it) },
                )
                return FeedReply(true, LettaJson.wire.encodeToJsonElement(FeedPage.serializer(), page))
            }
        }
        val factory = checkNotNull(FeedTimelineSource.rowsFor(link, Ids.agent, conversationId))
        val job = kotlinx.coroutines.Job()
        val first = factory(kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + job))
        advanceTimeBy(30000)
        runCurrent()
        assertEquals(6, requests)
        val rows = checkNotNull(first.value)
        check(rows.isNotEmpty())
        job.cancel()
        runCurrent()
        val reopened = factory(backgroundScope)
        assertEquals(rows, reopened.value)
        advanceTimeBy(5000)
        runCurrent()
        assertEquals(7, requests)
    }
}
