package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DiskHolderRecordsTest {
    private val key = HolderRecordKey(AgentId("a"), ConversationId("default"), 1u)
    private val turn = RequestId("turn")

    @Test
    fun fullArchiveDoesNotPreventDeliveryOrEraseDamagedBytes() = fixture { file ->
        val source = DiskHolderRecords(file)
        val first = source.append(key, turn, "a".repeat(2048))
        val last = source.close(key, turn, true)
        val rows = Files.readAllLines(file)
        val damage = byteArrayOf(-1, 10)
        Files.write(file, rows.dropLast(1))
        Files.write(file, damage, APPEND)
        Files.write(file, rows.takeLast(1), APPEND)
        val full = file.resolveSibling("${file.fileName}.rejected-full")
        java.io.RandomAccessFile(full.toFile(), "rw").use { it.setLength(32L * 1024 * 1024) }
        val recovered = DiskHolderRecords(file)
        assertEquals(listOf(first, last), recovered.after(key, 0, 3))
        recovered.acknowledged(key, 2)
        assertEquals(true, recovered.compactions > 0)
        val retained = readHistory(Files.readAllBytes(file)).filterIsInstance<RecoveryEntry.Damaged>().single()
        assertEquals(true, retained.bytes.contentEquals(damage))
        val reopened = DiskHolderRecords(file)
        assertEquals(emptyList(), reopened.pendingKeys())
        kotlinx.coroutines.runBlocking {
            assertEquals(false, reopened.awaitCommitted(key.agent, 10))
            assertEquals(true, reopened.checkpointFailure(key.agent).contains(file.parent.toString()))
            Files.delete(full)
            assertEquals(true, reopened.awaitCommitted(key.agent, 100))
        }
        assertEquals("/wo=", Files.readString(reopened.archive.list().single()))
    }

    @Test
    fun retirementKeepsUnacknowledgedAndBoundsClosedHistory() = fixture { file ->
        val source = DiskHolderRecords(file, closedLimit = 2)
        val ids = (1..3).map { RequestId("turn-$it") }
        val closed = ids.map { source.close(key, it, false) }
        source.acknowledged(key, 2)
        source.retireBefore(key.agent, 2u)
        assertEquals(listOf(closed.last()), source.after(key, 0, 10))
        assertEquals(closed.last(), source.close(key, ids.last(), true))
        source.acknowledged(key, 3)
        source.retireBefore(key.agent, 2u)
        assertEquals(0L, Files.size(file))
    }

    @Test
    fun smallAcknowledgementsDoNotRewriteTheLiveTail() = fixture { file ->
        val source = DiskHolderRecords(file)
        repeat(10) { source.append(key, turn, "x".repeat(1000)) }
        val before = Files.size(file)
        source.acknowledged(key, 1)
        assertEquals(0, source.compactions)
        check(Files.size(file) in before..(before + 200))
        source.acknowledged(key, 8)
        assertEquals(1, source.compactions)
        assertEquals(9L, DiskHolderRecords(file).after(key, 0, 10).first().seq)
        check(Files.size(file) < before)
    }

    @Test
    fun thirtyThousandCharactersStayBelowWriteBudget() = fixture { file ->
        val source = DiskHolderRecords(file)
        val snapshots = HolderTextSnapshots({ 0L }) { source.append(key, turn, it) }
        for (length in 4..30_000 step 4) snapshots.offer("message", "x".repeat(length), length)
        snapshots.flush()
        val deltas = source.after(key, 0, 200).filterIsInstance<HolderRecord.Delta>()
        assertEquals("x".repeat(30_000), deltas.last().json)
        assertEquals((1L..deltas.size.toLong()).toList(), deltas.map { it.seq })
        check(Files.size(file) < 2_000_000)
        check(source.appendForces < 200)
        println("holder snapshot budget: ${Files.size(file)} bytes, ${source.appendForces} file forces")
    }

    @Test
    fun recoveryLosesOnlyUnflushedInterval() = fixture { file ->
        var now = 0L
        val source = DiskHolderRecords(file)
        val snapshots = HolderTextSnapshots({ now }) { source.append(key, turn, it) }
        snapshots.offer("message", "first", 5)
        now += 250
        snapshots.flushDue()
        snapshots.offer("message", "first and unfinished", 20)
        val recovered = DiskHolderRecords(file).after(key, 0, 10)
        assertEquals(listOf(HolderRecord.Delta(1, turn, "first"), HolderRecord.Closed(2, turn, false)), recovered)
    }

    @Test
    fun recoveryDropsOnlyTornTailAndClosesOnce() = fixture { file ->
        val stored = DiskHolderRecords(file).append(key, turn, "{}")
        Files.writeString(file, "{torn", APPEND)
        val reopened = DiskHolderRecords(file)
        val closed = HolderRecord.Closed(2, turn, false)
        assertEquals(listOf(stored, closed), reopened.after(key, 0, 10))
        assertEquals(closed, reopened.close(key, turn, true))
        assertEquals(listOf(stored, closed), DiskHolderRecords(file).after(key, 0, 10))
    }

    @Test
    fun recoveryPreservesAlreadyDurableTerminalEvidence() = fixture { file ->
        val terminal = """{"message_type":"stop_reason","stop_reason":"end_turn"}"""
        DiskHolderRecords(file).append(key, turn, terminal)
        val reopened = DiskHolderRecords(file)
        assertEquals(HolderRecord.Closed(2, turn, true), reopened.after(key, 1, 10).single())
    }

    @Test
    fun capacityStillAllowsClosureAndAcknowledgementReclaimsSpace() = fixture { file ->
        val source = DiskHolderRecords(file, 1024)
        val first = source.append(key, turn, "{}")
        assertFailsWith<HolderRecordCapacity> { source.append(key, turn, "x".repeat(1024)) }
        val closed = source.close(key, turn, false)
        source.acknowledged(key, first.seq)
        assertEquals(listOf(closed), DiskHolderRecords(file, 1024).after(key, 0, 10))
        source.acknowledged(key, closed.seq)
        check(Files.size(file) < 1024)
        assertEquals(3L, source.append(key, RequestId("next"), "{}").seq)
    }

    private fun fixture(test: (java.nio.file.Path) -> Unit) {
        val directory = Files.createTempDirectory("holder-records")
        try { test(directory.resolve("records")) } finally { directory.toFile().deleteRecursively() }
    }
}
