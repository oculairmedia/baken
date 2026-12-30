package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.RecordRefusal
import ca.oculair.baken.data.node.carrier.turn.HolderImport
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.io.IOException

class HolderRecordImportTest : FeedJournalTestBase() {
    private val key = HolderRecordKey(AgentId("agent-test"), ConversationId("default"), 1uL)
    private val turn = RequestId("cm-import")

    @Test fun gapDuplicatesAndReopen() {
        val dir = directory()
        val store = start(dir)
        val close = HolderRecord.Closed(1, turn, false)
        assertEquals(HolderImport.Gap(1), store.holderRecordSink.import(key, listOf(close.copy(seq = 2))))
        assertEquals(HolderImport.Committed(1), store.holderRecordSink.import(key, listOf(close)))
        val again = start(dir)
        assertEquals(1L, again.holderRecordSink.watermark(key))
        val feed = JournalKey.of(key.agent, key.conversation)
        val before = again.page(feed, null, 100)
        assertEquals(HolderImport.Committed(1), again.holderRecordSink.import(key, listOf(close)))
        assertEquals(before, again.page(feed, null, 100))
    }

    @Test fun failuresBeforeAndAfterReplaceReopenAsWholeSnapshots() {
        for (afterReplace in listOf(false, true)) {
            val dir = directory()
            val failure = IOException("injected")
            val ops = if (afterReplace) FileOps(syncChecked = { throw failure })
                else FileOps(replaceChecked = { _, _ -> throw failure })
            val store = FeedJournalStore(dir, FeedRetention(), ::nextClock, ops)
            val close = HolderRecord.Closed(1, turn, false)
            assertEquals(HolderImport.Unavailable, store.holderRecordSink.import(key, listOf(close)))
            val restarted = start(dir)
            val feed = JournalKey.of(key.agent, key.conversation)
            assertEquals(if (afterReplace) 1L else 0L, restarted.holderRecordSink.watermark(key))
            assertEquals(if (afterReplace) 2 else 0, restarted.page(feed, null, 100).entries.size)
            assertEquals(HolderImport.Committed(1), restarted.holderRecordSink.import(key, listOf(close)))
            assertEquals(2, restarted.page(feed, null, 100).entries.size)
        }
    }

    @Test fun restartKeepsRemoteTurnOpenAndLocalWritesFollowIt() {
        val dir = directory()
        val first = start(dir)
        val feed = JournalKey.of(key.agent, key.conversation)
        val delta = HolderRecord.Delta(1, turn, tool)
        assertEquals(HolderImport.Committed(1), first.holderRecordSink.import(key, listOf(delta)))
        val store = start(dir)
        val earlier = store.page(feed, null, 1).cursor
        val later = store.page(feed, null, 100).cursor
        assertEquals(2, store.page(feed, null, 100).entries.size)
        val closed = HolderRecord.Closed(2, turn, true)
        assertEquals(HolderImport.Committed(2), store.holderRecordSink.import(key, listOf(closed)))
        store.openTurn(key.agent, key.conversation, "cm-local").append(tool)
        assertEquals(4, store.page(feed, earlier, 100).entries.size)
        assertEquals(3, store.page(feed, later, 100).entries.size)
    }

    @Test fun onlyOneUserEchoRegardlessOfArrivalOrder() {
        val echo = """{"message_type":"user_message","otid":"cm-import"}"""
        for (localFirst in listOf(true, false)) {
            val store = start(directory())
            val feed = JournalKey.of(key.agent, key.conversation)
            val local = store.openTurn(key.agent, key.conversation, turn.value)
            if (localFirst) local.append(echo)
            assertEquals(HolderImport.Committed(1), store.holderRecordSink.import(key, listOf(HolderRecord.Delta(1, turn, echo))))
            if (!localFirst) local.append(echo)
            assertEquals(1, store.page(feed, null, 100).entries.count { it.payload?.toString() == echo })
        }
    }

    @Test fun invalidSuffixAndRetentionKeepTheCommittedWatermark() {
        val dir = directory()
        val store = start(dir, FeedRetention(maxEntriesPerConversation = 4))
        val feed = JournalKey.of(key.agent, key.conversation)
        val prefix = (1L..12L).map { HolderRecord.Delta(it, turn, tool) }
        assertTrue(store.holderRecordSink.import(key, prefix + HolderRecord.Delta(13, turn, "[")) is HolderImport.Rejected)
        assertTrue(store.page(feed, null, 100).entries.size <= 4)
        assertEquals(12L, start(dir).holderRecordSink.watermark(key))
    }

    @Test fun growingAnswerWritesBatchBytesNotTheFullJournal() {
        val dir = directory()
        var written = 0L
        val ops = FileOps(append = { file, bytes ->
            written += bytes.size
            java.nio.file.Files.write(file, bytes, java.nio.file.StandardOpenOption.APPEND)
        })
        val store = FeedJournalStore(dir, FeedRetention(), ::nextClock, ops)
        val history = store.openTurn(key.agent, key.conversation, "cm-history")
        repeat(900) { history.append("""{"message_type":"tool_call_message","text":"${"x".repeat(4200)}"}""") }
        history.close(false)
        assertEquals(HolderImport.Committed(1), store.holderRecordSink.import(key, listOf(HolderRecord.Delta(1, turn, tool))))
        val before = written
        val start = System.nanoTime()
        val answer = """{"message_type":"assistant_message","text":"${"a".repeat(30_000)}"}"""
        assertEquals(HolderImport.Committed(2), store.holderRecordSink.import(key, listOf(HolderRecord.Delta(2, turn, answer))))
        val bytes = written - before
        println("holder import: $bytes bytes, ${System.nanoTime() - start} ns")
        assertTrue(bytes in 30_000..40_000)
        assertEquals(2L, start(dir).holderRecordSink.watermark(key))
    }

    @Test fun laterLocalEchoWithDistinctIdOpensAndPushes() {
        val store = start(directory())
        val echo = """{"message_type":"user_message","text":"same"}"""
        assertEquals(HolderImport.Committed(1), store.holderRecordSink.import(key, listOf(HolderRecord.Delta(1, turn, echo))))
        val feed = JournalKey.of(key.agent, key.conversation)
        val before = store.page(feed, null, 100).cursor
        var notified: Long? = null
        store.onAppended = { _, head -> notified = head }
        store.openTurn(key.agent, key.conversation, "cm-different").append(echo)
        assertEquals(before.seq, notified)
        assertEquals(listOf("turn_open", "stream_delta"), store.page(feed, before, 100).entries.map { it.kind })
    }

    @Test fun staleEpochIsRefusedAfterReopen() {
        val dir = directory()
        val record = HolderRecord.Closed(1, turn, false)
        val store = start(dir)
        assertEquals(HolderImport.Committed(1), store.holderRecordSink.import(key, listOf(record)))
        assertEquals(HolderImport.Committed(1), store.holderRecordSink.import(key.copy(epoch = 2uL), listOf(record)))
        assertEquals(HolderImport.Rejected(1, RecordRefusal.STALE), start(dir).holderRecordSink.import(key, listOf(record)))
    }

    @Test fun nonPositiveSequenceIsRejected() {
        val store = start(directory())
        assertEquals(HolderImport.Rejected(0, RecordRefusal.BAD_SEQUENCE),
            store.holderRecordSink.import(key, listOf(HolderRecord.Closed(0, turn, false))))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun twoViewersReceiveGrowingImportedText() = runTest {
        val host = RouterFeedHost(backgroundScope, directory())
        val conv = Conv.default
        val remote = HolderRecordKey(conv.agent, conv.conversation, 1uL)
        val viewers = listOf(host.device("phone"), host.device("desktop"))
        viewers.forEach { viewer ->
            viewer.call(ConversationFeedWire.SUBSCRIBE, buildJsonObject {
                put(ConversationFeedWire.CONVERSATION_ID, conv.conversation.value)
            })
        }
        listOf("one", "one two").forEachIndexed { index, text ->
            val delta = """{"message_type":"assistant_message","logical_message_id":"same","text":"$text"}"""
            val seq = index + 1L
            val batch = listOf(HolderRecord.Delta(seq, turn, delta))
            assertEquals(HolderImport.Committed(seq), host.journal.holderRecordSink.import(remote, batch))
            advanceTimeBy(17)
            runCurrent()
            viewers.forEach { assertTrue(it.received.last().toString().contains(text)) }
        }
    }

    @Test fun hundredBatchesVisitOnlyTheirTail() {
        val store = start(directory())
        val history = store.openTurn(key.agent, key.conversation, "cm-history")
        repeat(950) { history.append("""{"message_type":"tool_call_message","text":"${"x".repeat(4200)}"}""") }
        history.close(false)
        assertEquals(HolderImport.Committed(1), store.holderRecordSink.import(key, listOf(HolderRecord.Delta(1, turn, tool))))
        var visited = 0
        store.onImportEntriesVisited = { visited += it }
        repeat(100) { index ->
            val seq = index + 2L
            val delta = """{"message_type":"assistant_message","logical_message_id":"answer","text":"$seq"}"""
            assertEquals(HolderImport.Committed(seq), store.holderRecordSink.import(key, listOf(HolderRecord.Delta(seq, turn, delta))))
        }
        assertEquals(100, visited)
    }

    @Test fun evictionKeepsOnlyTheReplayFenceAndAllowsNewEpoch() {
        val dir = directory()
        val retention = FeedRetention(diskCeilingBytes = 12 * 1024)
        val store = start(dir, retention)
        val record = HolderRecord.Delta(1, turn, """{"text":"${"x".repeat(3000)}"}""")
        val batch = listOf(record, HolderRecord.Closed(2, turn, false))
        repeat(12) { index ->
            val other = key.copy(conversation = ConversationId("conv-$index"))
            assertEquals(HolderImport.Committed(2), store.holderRecordSink.import(other, batch))
        }
        val evicted = key.copy(conversation = ConversationId("conv-0"))
        val feed = JournalKey.of(evicted.agent, evicted.conversation)
        val reopened = start(dir, retention)
        assertTrue(reopened.page(feed, null, 100).entries.isEmpty())
        assertEquals(HolderImport.Committed(2), reopened.holderRecordSink.import(evicted, batch))
        assertTrue(reopened.page(feed, null, 100).entries.isEmpty())
        assertEquals(HolderImport.Committed(2), reopened.holderRecordSink.import(evicted.copy(epoch = 2uL), batch))
        assertTrue(reopened.page(feed, null, 100).entries.isNotEmpty())
    }

    private val tool = """{"message_type":"tool_call_message","tool_call_id":"a"}"""
}
