package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

internal class HolderRecoveryBoundaryTest {
    @TempDir lateinit var dir: java.nio.file.Path
    private val key = HolderRecordKey(AgentId("a"), ConversationId("default"), 1u)
    private val turn = RequestId("turn")

    private val path get() = dir.resolve("records")
    private val start = HolderRecordRow.start(key, turn)

    @Test fun unknownDamagedOwner() {
        Files.write(path, start.copy(agent = "missing", seq = 1).line())
        assertEquals(1, DiskHolderRecords(path).archive.list().size)
    }

    @Test fun blankTurn() {
        Files.write(path, start.line() + start.copy(turn = "", seq = 1, json = "bad").line())
        assertEquals(2, DiskHolderRecords(path).after(key, 0, 5).size)
    }

    @Test fun markerGapIsNotPaired() {
        Files.write(path, start.line() + start.copy(seq = 1, json = lossMarker(turn)).line() + start.closure(3, false).line())
        val old = key.copy(epoch = 0u)
        val store = DiskHolderRecords(path)
        store.close(old, turn, true)
        store.acknowledged(old, 1)
        store.retireBefore(key.agent, 1u)
        assertEquals(listOf(1L, 3L), DiskHolderRecords(path).after(key, 0, 4).map { it.seq })
    }

    @Test fun deferredDuplicateCannotReturn() {
        val live = start.copy(seq = 1, json = "x".repeat(4096))
        Files.write(path, start.line() + live.line() + live.copy(json = "duplicate").line())
        val full = dir.resolve("records.rejected-full")
        java.io.RandomAccessFile(full.toFile(), "rw").use { it.setLength(32L * 1024 * 1024) }
        val store = DiskHolderRecords(path)
        store.acknowledged(key, store.after(key, 0, 8).last().seq)
        assertTrue(store.compactions > 0)
        assertTrue(DiskHolderRecords(path).pendingKeys().isEmpty())
    }
}
