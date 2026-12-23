package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.feed.history.DefinitiveFeedHistoryFailure
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeedHistoryImportTest : FeedJournalTestBase() {
    @Test
    fun openingAndAppendingNeverWaitForBlockedHistory() {
        val store = start(directory())
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.settledPrefix = {
            if (it.conversationId == Conv.default.conversation) {
                reading.countDown()
                release.await()
            }
            emptyList()
        }
        val pool = Executors.newFixedThreadPool(3)
        try {
            val turn = pool.submit {
                store.writerFor(Conv.default, TurnName("buffered"))
                    .play(listOf(Delta.toolCall(CallId("call"))), Ending.Terminal)
            }
            val seconds = java.util.concurrent.TimeUnit.SECONDS
            assertTrue(reading.await(5, seconds))
            val other = pool.submit {
                store.pageOf(Conv.of("conv-unrelated"), null, 10)
            }
            turn.get(5, seconds)
            other.get(5, seconds)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun nonIoHistoryFailureDoesNotRejectTurn() {
        val store = start(directory())
        store.settledPrefix = { error("history unavailable") }
        store.writerFor(Conv.default, TurnName("buffered"))
            .play(listOf(Delta.toolCall(CallId("call"))), Ending.Terminal)
    }

    @Test
    fun publicationFailureBeforeReplaceKeepsTheLiveBuffer() = checkPublicationFailure(false)

    @Test
    fun publicationFailureAfterReplaceKeepsTheLiveWriterOnMain() = checkPublicationFailure(true)

    private fun checkPublicationFailure(afterReplace: Boolean) {
        val dir = directory()
        val defaults = FileOps()
        var fail = true
        val ops = FileOps(
            writeOwnerOnly = { path, text ->
                failPublish(path.parent == dir && fail && !afterReplace)
                defaults.writeOwnerOnly(path, text)
            },
            syncParentOf = { path ->
                failPublish(path.parent == dir && fail && afterReplace)
                defaults.syncParentOf(path)
            },
        )
        val store = FeedJournalStore(dir, FeedRetention(), { 1L }, ops).also { it.historyScope = historyScope }
        store.settledPrefix = { throw java.io.IOException("offline") }
        val writer = store.writerFor(Conv.default, TurnName("live"))
        writer.append(Delta.toolCall(CallId("first")))
        kotlin.test.assertFailsWith<java.io.IOException> { store.pageOf(Conv.default, null, 100) }
        store.settledPrefix = { emptyList() }
        if (afterReplace) store.pageOf(Conv.default, null, 100)
        else kotlin.test.assertFailsWith<java.io.IOException> { store.pageOf(Conv.default, null, 100) }
        writer.append(Delta.toolCall(CallId("second")))
        writer.close(terminalObserved = true)
        fail = false
        val expected = store.pageOf(Conv.default, null, 100)
        assertEquals(4, expected.entries.size)
        assertEquals(expected.seqs(), start(dir).pageOf(Conv.default, null, 100).seqs())
    }

    private fun failPublish(fail: Boolean) {
        if (fail) throw java.io.IOException("injected publication fault")
    }

    @Test
    fun restartReconcilesTheLeftoverBufferWithoutRepeatingItsRows() {
        val dir = directory()
        val defaults = FileOps()
        val ops = FileOps(delete = { path ->
            if (path.parent.fileName.toString() == "pending") throw java.io.IOException("cleanup unavailable")
            defaults.delete(path)
        })
        val store = FeedJournalStore(dir, FeedRetention(), { 1L }, ops).also { it.historyScope = historyScope }
        store.settledPrefix = { throw java.io.IOException("offline") }
        store.writerFor(Conv.default, TurnName("buffered"))
            .play(listOf(Delta.toolCall(CallId("once"))), Ending.Terminal)
        kotlin.test.assertFailsWith<java.io.IOException> { store.pageOf(Conv.default, null, 100) }
        store.settledPrefix = { emptyList() }
        val before = store.pageOf(Conv.default, null, 100)
        assertEquals(1, dir.resolve("pending").listDirectoryEntries("*.jsonl").size)
        assertEquals(before.seqs(), start(dir).pageOf(Conv.default, null, 100).seqs())
        assertTrue(dir.resolve("pending").listDirectoryEntries("*.jsonl").isEmpty())
    }

    @Test
    fun tornBufferAndTwoRunningTurnsCanBePublished() {
        val dir = directory()
        val store = start(dir)
        store.settledPrefix = { throw java.io.IOException("offline") }
        val orphan = store.writerFor(Conv.default, TurnName("orphan"))
        orphan.append(Delta.toolCall(CallId("orphan")))
        kotlin.test.assertFailsWith<java.io.IOException> { store.pageOf(Conv.default, null, 100) }
        val file = fileOf(dir.resolve("pending"))
        file.writeText(file.readText() + "{torn")
        val recovered = start(dir)
        recovered.settledPrefix = { throw java.io.IOException("offline") }
        val first = recovered.writerFor(Conv.default, TurnName("first"))
        val second = recovered.writerFor(Conv.default, TurnName("second"))
        first.append(Delta.toolCall(CallId("first")))
        second.append(Delta.toolCall(CallId("second")))
        kotlin.test.assertFailsWith<java.io.IOException> { recovered.pageOf(Conv.default, null, 100) }
        recovered.settledPrefix = { emptyList() }
        recovered.pageOf(Conv.default, null, 100)
        first.close(terminalObserved = false)
        second.close(terminalObserved = false)
        assertEquals(9, start(dir).pageOf(Conv.default, null, 100).entries.size)
    }

    @Test
    fun pendingDiskLimitDoesNotEvictPublishedJournals() {
        val dir = directory()
        val ceiling = 16 * 1024L
        val store = start(dir, FeedRetention(diskCeilingBytes = ceiling))
        store.write(Conv.default, TurnScript(TurnName("published"), listOf(Delta.toolCall(CallId("kept")))))
        val main = fileOf(dir)
        store.settledPrefix = { throw java.io.IOException("offline") }
        val text = Text("x".repeat(4 * 1024))
        (1..12).forEach { n ->
            store.write(Conv.of("conv-buffered-$n"), TurnScript(TurnName("turn-$n"), listOf(Delta.toolReturn(CallId("call"), text))))
        }
        assertTrue(Files.exists(main))
        assertTrue(dir.resolve("pending").listDirectoryEntries("*.jsonl").sumOf(Files::size) <= ceiling)
    }

    @Test
    fun damagedHistoryServesBufferedRowsAndRepairCanReplaceTheProvisionalCursor() = kotlinx.coroutines.runBlocking {
        val store = start(directory())
        store.settledPrefix = { throw DefinitiveFeedHistoryFailure("damaged") }
        store.writerFor(Conv.default, TurnName("live"))
            .play(listOf(Delta.toolCall(CallId("visible"))), Ending.Terminal)
        val key = JournalKey.of(Conv.default.agent, Conv.default.conversation)
        val provisional = store.subscribePage(key, null, 100)
        assertTrue(provisional.entries.isNotEmpty())
        val live = store.writerFor(Conv.default, TurnName("second-live"))
        live.play(listOf(Delta.toolCall(CallId("next"))), Ending.Terminal)
        val pushed = checkNotNull(store.pushPage(key, provisional.cursor.seq, 100))
        assertEquals(provisional.cursor.epoch, pushed.cursor.epoch)
        assertEquals(3, pushed.entries.size)
        store.settledPrefix = { emptyList() }
        val repaired = store.subscribePage(key, provisional.cursor, 100)
        assertEquals(ConversationFeedWire.MODE_SNAPSHOT, repaired.mode)
        assertTrue(repaired.entries.isNotEmpty())
    }
}
