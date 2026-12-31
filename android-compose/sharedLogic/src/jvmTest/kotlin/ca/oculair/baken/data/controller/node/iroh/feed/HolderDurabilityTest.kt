package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.feed.notice.HolderHistoryText

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.node.carrier.turn.RecordRefusal
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.joinwriter.turn.DiskHolderRecords
import ca.oculair.baken.data.node.managed.routing.DispatchLedger
import ca.oculair.baken.data.node.managed.routing.HolderRoute
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HolderDurabilityTest : FeedJournalTestBase() {
    private val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 1u)
    private val id = RequestId("message")
    private val target = HolderRoute.Remote("shell", 1u, CoreNodeId("ab".repeat(32)))

    @Test fun fallbackKeepsDifferentRequestedChatsDistinct() {
        val store = start(directory())
        val feed = JournalKey.of(key.agent, ConversationId("default"))
        assertTrue(store.holderRecordSink.notice(key, "peer", "Desk"))
        val first = store.page(feed, null, 100)
        assertTrue(store.holderRecordSink.notice(key.copy(conversation = ConversationId("second")), "peer", "Desk"))
        assertTrue(store.page(feed, null, 100) != first)
    }

    @Test fun defaultAliasesShareTheOriginalNotice() {
        val store = start(directory())
        val alias = key.copy(conversation = ConversationId("conv-default-agent"))
        val canonical = key.copy(conversation = ConversationId("default"))
        val feed = JournalKey.of(key.agent, canonical.conversation)
        assertTrue(store.holderRecordSink.notice(alias, "peer", "Desk"))
        val page = store.page(feed, null, 100)
        assertTrue(store.holderRecordSink.notice(canonical, "peer", "Desk"))
        assertEquals(page, store.page(feed, null, 100))
    }

    @Test fun creatingChatDoesNotDuplicateFallbackNotice() {
        val root = directory()
        val store = start(root)
        assertTrue(store.holderRecordSink.notice(key, "peer", "Desk"))
        store.openTurn(key.agent, key.conversation, "first").close(true)
        val reopened = start(root)
        val feed = JournalKey.of(key.agent, key.conversation)
        val before = reopened.page(feed, null, 100)
        assertTrue(reopened.holderRecordSink.notice(key, "peer", "Desk"))
        assertEquals(before, reopened.page(feed, null, 100))
    }

    @Test fun oneNoticePerPeerInExistingConversation() {
        val root = directory()
        val before = start(root)
        val writer = before.openTurn(key.agent, key.conversation, "first")
        writer.append("""{"message_type":"assistant_message","text":"existing"}""")
        writer.close(true)
        val feed = JournalKey.of(key.agent, key.conversation)
        val first = before.page(feed, null, 100)
        assertTrue(before.holderRecordSink.notice(key, "peer", "Desk"))
        val after = before.page(feed, null, 100)
        assertTrue(after != first)
        assertTrue(before.holderRecordSink.notice(key, "peer", "Renamed"))
        assertEquals(after, before.page(feed, null, 100))
    }

    @Test fun fullArchiveReportsCountSizeAndDirectory() {
        val dir = directory()
        val archive = ca.oculair.baken.data.node.joinwriter.turn.RejectedHistory(dir.resolve("records"), 0)
        archive.damaged(byteArrayOf(1))
        val message = checkNotNull(archive.blocked)
        assertTrue(message.contains("1") && message.contains("4") && message.contains(dir.toString()))
    }

    @Test fun noticeNamesTheDevice() {
        assertEquals("Part of the history is only on Desk.", HolderHistoryText(java.util.Locale.ENGLISH).text("notice", "Desk"))
        assertEquals("Une partie de la conversation reste sur Desk.", HolderHistoryText(java.util.Locale.FRENCH).text("notice", "Desk"))
    }

    @Test fun replaySeeds() {
        val traces = mutableSetOf<List<Int>>()
        for (seed in 0 until 200) {
            try {
                traces.add(exercise(seed))
            } catch (failure: Throwable) {
                throw AssertionError("seed=$seed", failure)
            }
        }
        println("Distinct holder sequences: ${traces.size}")
        assertEquals(200, traces.size)
    }

    private fun exercise(seed: Int): List<Int> {
        val random = kotlin.random.Random(seed)
        val root = directory()
        val path = root.resolve("records")
        val source = DiskHolderRecords(path)
        val original = source.append(key, id, "payload")
        source.close(key, id, false)
        val reason = RecordRefusal.entries[seed % RecordRefusal.entries.size]
        val ledger = DispatchLedger(root)
        ledger.pin(id, target, 10)
        if (random.nextBoolean()) blocked(path, 1) { source.acknowledged(key, 1) }
        if (reason == RecordRefusal.BAD_DELTA) source.quarantine(key, 1)
        else repeat(3) { DiskHolderRecords(path).retryOrRefuse(key) }
        val trace = List(20) { random.nextInt(4) }
        simulateServer(root, trace)
        val recovered = DiskHolderRecords(path)
        recovered.pendingKeys()
        val archived = recovered.archive.list().flatMap { recovered.archive.read(it) }
        assertTrue(archived.any { it.record() == original })
        val restarted = DispatchLedger(root)
        assertEquals(target, restarted.pending(id)?.target())
        restarted.expire(86_400_010L)
        assertTrue(DispatchLedger(root).isSpent(id))
        if (random.nextBoolean()) {
            assertTrue(recovered.checkpointFailure(key.agent).isNotBlank())
        } else {
            recovered.confirmed(key, 2)
            assertTrue(DiskHolderRecords(path).pendingKeys().isEmpty())
        }
        return trace
    }

    private fun simulateServer(root: Path, events: List<Int>) {
        val executed = mutableSetOf<HolderRoute.Remote>()
        var server = DispatchLedger(root)
        fun resend(route: HolderRoute.Remote) {
            if (server.isSpent(id) || server.pending(id)?.target() != route) return
            val journal = ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnJournal(root, { 10L })
            if (journal.reserve(id, 10) == null) assertTrue(executed.add(route))
        }
        resend(target)
        server = DispatchLedger(root)
        resend(target)
        events.forEach { event ->
            when (event) {
                0 -> server = DispatchLedger(root)
                1 -> resend(target.copy(epoch = 2u))
                2 -> resend(target)
                else -> server.expire(100)
            }
        }
        assertEquals(setOf(target), executed)
    }

    @Test fun unavailableDestinationsNeverAuthorizeLoss() {
        for (attempts in listOf(1, 5)) {
            recordFailures(attempts)
            ledgerFailures(attempts)
            markerFailures(attempts)
        }
    }

    private fun blocked(path: Path, attempts: Int, operation: () -> Unit) {
        val backup = path.resolveSibling("backup")
        if (Files.exists(path)) Files.move(path, backup)
        Files.createDirectory(path)
        repeat(attempts) { assertFailsWith<IOException> { operation() } }
        Files.delete(path)
        if (Files.exists(backup)) Files.move(backup, path)
    }

    private fun recordFailures(attempts: Int) {
        val root = directory()
        val path = root.resolve("records")
        val source = DiskHolderRecords(path)
        blocked(path, attempts) { source.begin(key, id) }
        source.begin(key, id)
        blocked(path, attempts) { source.append(key, id, "bad") }
        val original = source.append(key, id, "bad")
        blocked(path, attempts) { source.close(key, id, false) }
        source.pendingKeys()
        blocked(root.resolve("records.retries"), attempts) { source.retryOrRefuse(key) }
        blocked(path, attempts) { source.quarantine(key, 1) }
        assertEquals(original, DiskHolderRecords(path).after(key, 0, 1).single())
        val archive = source.archive.list().single()
        blocked(archive, attempts) { source.quarantine(key, 1) }
        source.quarantine(key, 1)
        assertEquals(original, source.archive.read(archive).single().record())
        blocked(path, attempts) { source.acknowledged(key, 2) }
        assertEquals(2, DiskHolderRecords(path).after(key, 0, 2).size)
    }

    private fun ledgerFailures(attempts: Int) {
        val root = directory()
        val ledger = DispatchLedger(root)
        blocked(root.resolve("message.dispatch-pin"), attempts) { ledger.pin(id, target, 10) }
        ledger.pin(id, target, 10)
        blocked(root.resolve("dispatch.spent"), attempts) { ledger.finish(id) }
        val recovered = DispatchLedger(root)
        assertEquals(target, recovered.pending(id)?.target())
        recovered.finish(id)
        assertTrue(DispatchLedger(root).isSpent(id))
    }

    private fun markerFailures(attempts: Int) {
        val root = directory()
        val ops = FileOps(replaceChecked = { _, _ -> throw IOException("full") })
        val sink = FeedJournalStore(root, FeedRetention(), ::nextClock, ops).holderRecordSink
        repeat(attempts) { assertEquals(false, sink.notice(key, "a".repeat(64), "tablet")) }
        repeat(2) { assertTrue(start(root).holderRecordSink.notice(key, "a".repeat(64), "tablet")) }
    }
}
