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

import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

internal class HolderRecoveryInvariantTest {
    @TempDir lateinit var dir: java.nio.file.Path
    private val key = HolderRecordKey(AgentId("a"), ConversationId("default"), 1u)
    private val turn = RequestId("turn")

    @Test fun rejectedSequenceCannotPoisonClosureCache() {
        val state = HolderRecordState(1)
        val row = HolderRecordRow.start(key, turn).closure(1, true)
        state.add(row)
        assertFailsWith<IllegalStateException> { state.add(row.copy(terminal = false)) }
        assertEquals(row.record() as HolderRecord.Closed, state.closed[turn])
    }

    @Test fun parsedDamageOnlyMarksItsOwnTurn() {
        val file = dir.resolve("records")
        val source = DiskHolderRecords(file)
        val other = key.copy(agent = AgentId("other"))
        source.begin(key, turn)
        source.begin(other, turn)
        Files.write(file, HolderRecordRow.start(key, turn).copy(seq = 1).line(), APPEND)
        val recovered = DiskHolderRecords(file)
        assertEquals(2, recovered.after(key, 0, 3).size)
        assertEquals(listOf(HolderRecord.Closed(1, turn, false)), recovered.after(other, 0, 3))
    }

    @Test fun closureWinsOverMarkerAtCapacity() = exercise(0, false, 0)
    @Test fun archiveWriteFailureIsRetryable() = exercise(1, true, 1024)

    @Test fun seededRecovery() {
        repeat(200) { seed ->
            val random = kotlin.random.Random(seed)
            try {
                exercise(seed, random.nextBoolean(), random.nextInt(340))
            } catch (failure: Throwable) {
                throw AssertionError("seed=$seed", failure)
            }
        }
    }

    private fun exercise(seed: Int, fail: Boolean, spare: Int) {
        val file = dir.resolve("records-$seed")
        val valid = DiskHolderRecords(file).append(key, turn, "x".repeat(512 + seed))
        val corrupt = "broken-$seed\n".encodeToByteArray()
        Files.write(file, corrupt, APPEND)
        val archive = RejectedHistory(file)
        archive.damaged(corrupt)
        val path = archive.list().single()
        Files.delete(path)
        if (fail) Files.createDirectory(path)
        val limit = Files.size(file) + HolderRecordRow.start(key, turn).closure(Long.MAX_VALUE, false).line().size + spare
        val reopened = DiskHolderRecords(file, limit)
        assertEquals(valid, reopened.after(key, 0, 1).single())
        assertTrue(reopened.after(key, 0, 4).last() is HolderRecord.Closed)
        if (fail) Files.delete(path)
        reopened.acknowledged(key, valid.seq)
        assertTrue(reopened.archive.flushDamage())
        assertTrue(Files.isRegularFile(path))
        assertTrue(DiskHolderRecords(file, limit).after(key, valid.seq, 5).any { it is HolderRecord.Delta })
    }
}
