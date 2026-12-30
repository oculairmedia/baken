package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.RecordRefusal
import ca.oculair.baken.data.node.carrier.turn.HolderImport
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.io.TempDir

internal class HolderRecordSenderTest {
    @TempDir lateinit var directory: Path

    private val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 1u)

    @Test
    fun closureRetriesAfterDiskRecovery() = runTest {
        val file = directory.resolve("records")
        val backup = directory.resolve("backup")
        val source = DiskHolderRecords(file)
        val turn = RequestId("turn")
        source.begin(key, turn)
        java.nio.file.Files.move(file, backup)
        java.nio.file.Files.createDirectory(file)
        kotlin.test.assertFailsWith<java.io.IOException> { source.close(key, turn, false) }
        backgroundScope.launch { sendPendingHolderRecords(source) { _, _ -> HolderImport.Committed(1) } }
        testScheduler.runCurrent()
        java.nio.file.Files.delete(file)
        java.nio.file.Files.move(backup, file)
        assertEquals(true, source.awaitCommitted(key.agent, 2000))
        assertEquals(emptyList(), DiskHolderRecords(file).pendingKeys())
    }

    @Test
    fun retriesSurviveEachRestartUntilNoticeIsSaved() = runTest {
        val path = directory.resolve("records")
        DiskHolderRecords(path).close(key, RequestId("turn"), false)
        repeat(3) { DiskHolderRecords(path).retryOrRefuse(key) }
        val source = DiskHolderRecords(path)
        assertEquals(emptyList(), source.pendingKeys())
        assertEquals(1, source.notices.size)
        source.confirmed(key, 1)
        assertEquals(true, DiskHolderRecords(path).awaitCommitted(key.agent, 10))
    }

    @Test
    fun repeatedGapRequiresNoticeAndUnavailableReportsRetry() = runTest {
        val source = DiskHolderRecords(directory.resolve("records"))
        source.close(key, RequestId("turn"), false)
        var calls = 0
        backgroundScope.launch {
            sendPendingHolderRecords(source, { _, _ -> HolderImport.Unavailable }) { _, _ ->
                calls++
                HolderImport.Gap(1)
            }
        }
        testScheduler.advanceTimeBy(3000)
        assertEquals(3, calls)
        assertEquals(ca.oculair.baken.data.controller.node.iroh.feed.notice.HolderHistoryText().text("retry"),
            source.checkpointFailure(key.agent))
    }

    @Test
    fun unknownCodeCannotLoop() = runTest {
        val source = DiskHolderRecords(directory.resolve("records"))
        source.close(key, RequestId("turn"), false)
        val code = RecordRefusal.decode("FUTURE")
        assertEquals(RecordRefusal.UNKNOWN, code)
        var calls = 0
        backgroundScope.launch {
            sendPendingHolderRecords(source) { _, _ ->
                calls++
                HolderImport.Rejected(0, code)
            }
        }
        testScheduler.advanceTimeBy(5000)
        assertEquals(3, calls)
    }

    @Test
    fun rejectedRecordDoesNotReplaceNextDelta() {
        val file = directory.resolve("records")
        val source = DiskHolderRecords(file)
        val turn = RequestId("turn")
        source.append(key, turn, "bad")
        val good = source.append(key, turn, "good")
        source.close(key, turn, true)
        source.quarantine(key, 1)
        assertEquals(good, DiskHolderRecords(file).after(key, 1, 1).single())
    }

    @Test
    fun damagedFinalDeltaIsArchivedAndMarkedBeforeClose() {
        val path = directory.resolve("records")
        DiskHolderRecords(path).begin(key, RequestId("turn"))
        val bytes = byteArrayOf(-1, 10)
        java.nio.file.Files.write(path, bytes, java.nio.file.StandardOpenOption.APPEND)
        val source = DiskHolderRecords(path)
        val rows = source.after(key, 0, 3)
        assertEquals(true, (rows.first() as HolderRecord.Delta).json.contains("notice-"))
        assertEquals(2L, rows.last().seq)
        assertEquals("/wo=", java.nio.file.Files.readString(source.archive.list().single()))
    }

    @Test
    fun incompleteRecordIsArchivedInsteadOfBreakingStartup() {
        val path = directory.resolve("records")
        val turn = RequestId("turn")
        DiskHolderRecords(path).begin(key, turn)
        val invalid = HolderRecordRow.start(key, turn).copy(seq = 1)
        java.nio.file.Files.write(path, invalid.line(), java.nio.file.StandardOpenOption.APPEND)
        val recovered = DiskHolderRecords(path)
        assertEquals(1, recovered.archive.list().size)
        assertEquals(2, recovered.after(key, 0, 2).size)
    }

    @Test
    fun corruptMiddleLineKeepsTheTail() {
        val file = directory.resolve("records")
        val source = DiskHolderRecords(file)
        source.close(key, RequestId("first"), false)
        val last = source.close(key, RequestId("last"), false)
        val lines = java.nio.file.Files.readAllLines(file).toMutableList()
        lines.add(1, "broken")
        java.nio.file.Files.write(file, lines)
        assertEquals(last, DiskHolderRecords(file).after(key, 1, 1).single())
    }

    @Test
    fun stalePlacementRetriesWhenTheRouteRecovers() = runTest {
        val source = DiskHolderRecords(directory.resolve("records"))
        val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 1u)
        source.close(key, RequestId("turn"), false)
        var attempts = 0
        backgroundScope.launch {
            sendPendingHolderRecords(source) { _, _ ->
                if (attempts++ == 0) HolderImport.Rejected(0, RecordRefusal.STALE) else HolderImport.Committed(1)
            }
        }
        assertEquals(true, source.awaitCommitted(key.agent, 1000))
    }

    @Test
    fun permanentRejectionArchivesAndCommitsInterruptedClosure() = runTest {
        val source = DiskHolderRecords(directory.resolve("records"))
        val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 1u)
        val turn = RequestId("turn")
        source.append(key, turn, "bad")
        source.close(key, turn, true)
        backgroundScope.launch {
            sendPendingHolderRecords(source) { _, next ->
                val batch = next(0)
                if ((batch.first() as? HolderRecord.Delta)?.json == "bad") HolderImport.Rejected(1, RecordRefusal.BAD_DELTA)
                else HolderImport.Committed(batch.last().seq)
            }
        }
        assertEquals(true, source.awaitCommitted(key.agent, 1000))
        assertEquals(true, java.nio.file.Files.list(directory).use { paths -> paths.anyMatch { "rejected" in it.toString() } })
    }

    @Test
    fun durableAppendWakesIdleSenderAndRetryDoesNotAcknowledge() = runTest {
        val source = DiskHolderRecords(directory.resolve("records"))
        val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 1u)
        val sender = backgroundScope.launch {
            var attempts = 0
            sendPendingHolderRecords(source) { actual, next ->
                assertEquals(key, actual)
                val record = next(0).single()
                if (attempts++ == 0) HolderImport.Unavailable else HolderImport.Committed(record.seq)
            }
        }
        yield()
        val record = source.append(key, RequestId("turn"), "{}")
        testScheduler.runCurrent()
        assertEquals(listOf(record), source.after(key, 0, 1))
        testScheduler.advanceTimeBy(251)
        testScheduler.runCurrent()
        assertEquals(emptyList(), source.after(key, 0, 1))
        sender.cancel()
    }

    @Test
    fun restoredStoreRefusesOnlyTheKeyWithAnImpossibleWatermark() = runTest {
        val source = DiskHolderRecords(directory.resolve("records"))
        val bad = HolderRecordKey(AgentId("agent"), ConversationId("bad"), 1u)
        val good = bad.copy(conversation = ConversationId("good"))
        val turn = RequestId("turn")
        val retained = source.append(bad, turn, "{}")
        source.append(good, turn, "{}")
        backgroundScope.launch {
            sendPendingHolderRecords(source) { key, _ -> HolderImport.Committed(if (key == bad) 2 else 1) }
        }
        testScheduler.runCurrent()
        assertEquals(emptyList(), source.pendingKeys())
        assertEquals(listOf(retained), source.after(bad, 0, 1))
        assertEquals(emptyList(), source.after(good, 0, 1))
    }

    @Test
    fun checkpointWaitsForClosedRecordAndTimesOutWithoutCommit() = runTest {
        val source = DiskHolderRecords(directory.resolve("records"))
        val key = HolderRecordKey(AgentId("agent"), ConversationId("chat"), 1u)
        val closed = source.close(key, RequestId("turn"), true)
        assertEquals(false, source.awaitCommitted(key.agent, 10))
        launch { source.acknowledged(key, closed.seq) }
        assertEquals(true, source.awaitCommitted(key.agent, 100))
    }
}
