package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.controller.node.iroh.feed.Conv
import ca.oculair.baken.data.controller.node.iroh.feed.RouterFeedHost
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedCursor
import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.feed.wire.FeedPage
import kotlin.test.Test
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

    private fun largeImage(): FeedImage {
        val image = FeedImage(conv.agent, conv.conversation)
        repeat(750) { index ->
            val body = "$index:" + "a".repeat(3867)
            val delta = text("turn-$index", "message-$index", body, index + 1)
            image.projector.apply(delta)
            image.turns.apply(delta)
        }
        image.rows = image.projector.items()
        check(image.rows.isNotEmpty())
        image.follower.onPage(FeedPage("snapshot", null, FeedCursor(1, 750), 1, 750, false, emptyList()))
        return image
    }

    @Test
    fun streamedImageAndByteEviction() = runTest {
        HeldFeeds.clear()
        val host = RouterFeedHost(backgroundScope)
        val links = List(6) { host.device("phone-$it") }
        val image = largeImage()
        repeat(1500) { index ->
            image.projector.apply(text("turn-749", "message-749", "z".repeat(4096), 751 + index))
        }
        image.rows = image.projector.items()
        fun store(link: FeedLink, value: FeedImage) {
            val (lease, _) = HeldFeeds.take(link, conv.agent, conv.conversation)
            HeldFeeds.release(lease, value)
        }
        store(links.first(), image)
        check(image.bytes <= 16L * 1024 * 1024)
        for (link in links.slice(1..2)) store(link, largeImage())
        val (lease, retained) = HeldFeeds.take(links.first(), conv.agent, conv.conversation)
        check(retained === image)
        HeldFeeds.release(lease, image)
        for (link in links.drop(3)) store(link, largeImage())
        check(HeldFeeds.take(links[1], conv.agent, conv.conversation).second == null)
        check(HeldFeeds.take(links.last(), conv.agent, conv.conversation).second != null)
        HeldFeeds.clear()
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
