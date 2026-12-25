package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.controller.node.iroh.feed.Conv
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedCursor
import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.feed.wire.FeedPage
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class FeedImageBudgetTest {
    private val conv = Conv.default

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
    fun parkedReturnIsCharged() {
        val image = FeedImage(conv.agent, conv.conversation)
        val body = "x".repeat(256 * 1024)
        image.projector.apply(FeedDelta(1, 1, ConversationFeedWire.KIND_STREAM_DELTA, "turn", buildJsonObject {
            put("message_type", "tool_return_message")
            put("id", "return-one")
            put("logical_message_id", "tr-one")
            put("turn_id", "turn")
            put("run_id", "run-turn")
            put("status", "success")
            put("tool_call_id", "one")
            put("tool_return", body)
        }))
        assertTrue(image.projector.estimatedBytes() >= body.length * 2L, "unmatched tool output remains resident")
    }

    private fun largeImage(): FeedImage {
        val image = FeedImage(conv.agent, conv.conversation)
        repeat(750) { index ->
            val body = "$index:" + "a".repeat(3867)
            val delta = text("turn-$index", "message-$index", body, index + 1)
            image.projector.apply(delta)
            image.turns.apply(delta)
        }
        image.rows = image.projector.items()
        assertTrue(image.rows.isNotEmpty())
        image.follower.onPage(FeedPage("snapshot", null, FeedCursor(1, 750), 1, 750, false, emptyList()))
        return image
    }

    @Test
    fun streamedImageAndByteEviction() = runTest {
        val feeds = HeldFeeds(backgroundScope)
        val links = List(6) { "phone-$it" }
        val image = largeImage()
        repeat(1500) { index ->
            image.projector.apply(text("turn-749", "message-749", "z".repeat(4096), 751 + index))
        }
        image.rows = image.projector.items()
        fun store(link: String, value: FeedImage) {
            val (lease, _) = feeds.take(link, conv.agent, conv.conversation)
            feeds.release(lease, value)
        }
        store(links.first(), image)
        assertTrue(image.bytes <= 16L * 1024 * 1024)
        for (link in links.slice(1..2)) store(link, largeImage())
        val (lease, retained) = feeds.take(links.first(), conv.agent, conv.conversation)
        assertTrue(retained === image)
        feeds.release(lease, image)
        for (link in links.drop(3)) store(link, largeImage())
        assertTrue(feeds.take(links[1], conv.agent, conv.conversation).second == null)
        assertTrue(feeds.take(links.last(), conv.agent, conv.conversation).second != null)
        feeds.clear()
    }

    @Test
    fun heapAfterGc() {
        if (System.getProperty("feedHeapProbe") != "1") return
        largeImage().projector.estimatedBytes()
        val before = usedHeap()
        val retained = largeImage()
        val delta = usedHeap() - before
        println("feed_image_heap_bytes=$delta estimated_bytes=${retained.projector.estimatedBytes()}")
        java.lang.ref.Reference.reachabilityFence(retained)
    }

    private fun usedHeap(): Long {
        val runtime = Runtime.getRuntime()
        repeat(3) { runtime.gc() }
        return runtime.totalMemory() - runtime.freeMemory()
    }
}
