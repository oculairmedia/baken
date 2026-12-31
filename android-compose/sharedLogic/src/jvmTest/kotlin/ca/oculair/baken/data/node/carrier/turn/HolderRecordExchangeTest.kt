package ca.oculair.baken.data.node.carrier.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

internal class HolderRecordExchangeTest {
    @Test
    fun onlyServerRecordedPeerAndConversationCanUsePriorPlacement() {
        val root = java.nio.file.Files.createTempDirectory("placement")
        try {
            val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 2u)
            ca.oculair.baken.data.node.managed.turn.NoticePlacements(root).remember("peer", key)
            val reopened = ca.oculair.baken.data.node.managed.turn.NoticePlacements(root)
            assertEquals(true, reopened.has("peer", key))
            assertEquals(false, reopened.has("other", key))
            assertEquals(false, reopened.has("peer", key.copy(conversation = ConversationId("foreign"))))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun onlyConclusivePlacementCanReject() {
        assertEquals(HolderRecordPlacement.Unknown, classifyHolderPlacement(null, 2u, "peer", null, false))
        assertEquals(HolderRecordPlacement.Unknown, classifyHolderPlacement(1u, 2u, "peer", "other", true))
        assertEquals(HolderRecordPlacement.Unknown, classifyHolderPlacement(2u, 2u, "peer", "peer", false))
        assertEquals(HolderRecordPlacement.Current, classifyHolderPlacement(2u, 2u, "peer", "peer", true))
        assertEquals(HolderRecordPlacement.Stale, classifyHolderPlacement(2u, 2u, "peer", "other", true))
        assertEquals(HolderRecordPlacement.Stale, classifyHolderPlacement(3u, 2u, "peer", "peer", true))
    }

    @Test
    fun resumeAndRefuseOnTheSameStream() = runTest {
        val requests = Channel<String>()
        val responses = Channel<String>()
        val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 2u)
        val delta = HolderRecord.Delta(5, RequestId("turn"), "x".repeat(200_000))
        val closed = HolderRecord.Closed(6, delta.turn, true)
        val sink = object : HolderRecordSink {
            override fun notice(key: HolderRecordKey, peer: String, device: String) = true
            override fun watermark(key: HolderRecordKey) = 4L
            override fun import(key: HolderRecordKey, records: List<HolderRecord>): HolderImport {
                assertEquals(listOf(delta, closed), records)
                return HolderImport.Committed(6)
            }
        }
        val server = launch {
            val holder = NoticeHolder("peer") { it == key }
            serveHolderRecords({ requests.receiveCatching().getOrNull() }, { responses.send(it) }, sink, holder) {
                when {
                    it == key -> HolderRecordPlacement.Current
                    it.epoch < key.epoch -> HolderRecordPlacement.Stale
                    else -> HolderRecordPlacement.Unknown
                }
            }
        }
        val client = HolderRecordExchange({ responses.receive() }, { requests.send(it) })
        assertEquals(HolderImport.Committed(6), client.exchange(key) { mark ->
            assertEquals(4L, mark)
            listOf(delta, closed)
        })
        assertEquals(HolderImport.Rejected(0, RecordRefusal.STALE), client.exchange(key.copy(epoch = 1u)) {
            error("unauthorized key revealed a watermark")
        })
        assertEquals(HolderImport.Unavailable, client.exchange(key.copy(epoch = 3u)) {
            error("unknown placement revealed a watermark")
        })
        val denied = client.notice(key.copy(epoch = 1u), "a".repeat(64))
        assertEquals(HolderImport.Rejected(0, RecordRefusal.STALE), denied)
        assertEquals(HolderImport.Committed(0), client.notice(key, "b".repeat(64)))
        requests.close()
        server.join()
    }
}
