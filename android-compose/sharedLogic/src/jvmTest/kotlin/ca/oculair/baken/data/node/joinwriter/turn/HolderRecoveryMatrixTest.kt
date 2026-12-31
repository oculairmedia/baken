package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

internal class HolderRecoveryMatrixTest {
    @TempDir lateinit var dir: java.nio.file.Path
    private val key = HolderRecordKey(AgentId("a"), ConversationId("default"), 1u)
    private val turn = RequestId("turn")

    private val start = HolderRecordRow.start(key, turn)

    private val other = key.copy(agent = AgentId("b"))
    private val control = HolderRecordRow.start(other, turn).closure(1, true)
    private val first = start.copy(seq = 1, json = "x".repeat(512))
    private val last = start.closure(3, true)

    @Test fun exhaustiveReopens() {
        var count = 0
        val cases = mutations().flatMap { damage -> (0..3).flatMap { pos -> (0..2).map { Triple(damage, pos, it) } } }
        for ((damage, position, mode) in cases) {
            val folder = Files.createDirectory(dir.resolve("case-${count++}"))
            val file = folder.resolve("records")
            val lines = mutableListOf(start.line(), first.line(), last.line())
            lines.add(position, damage)
            Files.write(file, lines.fold(control.line()) { bytes, row -> bytes + row })
            val limit = Files.size(file) + 1
            val block = blockArchive(file, damage, mode)
            repeat(3) { pass ->
                val store = DiskHolderRecords(file, limit)
                val expected = if (pass == 0) listOf(first.record(), last.record()) else listOf(last.record())
                assertEquals(expected, store.after(key, 0, 8), "case=$count pass=$pass")
                assertEquals(listOf(control.record()), store.after(other, 0, 8))
                assertEquals(last.record(), store.close(key, turn, true))
                checkDamage(store, file, damage)
                if (pass == 0) store.acknowledged(key, 1)
                if (pass == 1 && block != null) Files.delete(block)
            }
        }
        println("Recovery matrix: $count files, ${count * 3} openings")
    }

    @Test fun interruptedRecoveryKeepsLossClosure() {
        for (stop in 1..5) {
            val file = Files.createDirectory(dir.resolve("stop-$stop")).resolve("records")
            val open = HolderRecordRow.start(other, turn)
            val damage = first.copy(terminal = true).line()
            Files.write(file, open.line() + start.line() + damage + byteArrayOf(123))
            var operations = 0
            kotlin.test.assertFailsWith<java.io.IOException> {
                DiskHolderRecords(file) {
                    if (++operations == stop) throw java.io.IOException("interrupted")
                }
            }
            val reopened = DiskHolderRecords(file)
            val marker = start.copy(seq = 1, json = lossMarker(turn))
            assertEquals(listOf(marker.record(), start.closure(2, false).record()), reopened.after(key, 0, 8))
            assertEquals(listOf(open.closure(1, false).record()), reopened.after(other, 0, 8))
        }
    }

    private fun mutations(): List<ByteArray> = buildList {
        val delta = start.copy(seq = 2, json = "bad")
        val floor = HolderRecordRow.watermark(key, 1)
        add(start.copy(turn = null).line())
        for (row in listOf(start, last, start.copy(seq = 3, lost = true), floor.copy(advance = true), floor)) {
            add(row.copy(seq = -1).line())
            add(row.copy(agent = "").line())
        }
        val fields = Json.parseToJsonElement(delta.line().decodeToString()).jsonObject
        for (name in fields.keys) {
            add((JsonObject(fields - name).toString() + "\n").encodeToByteArray())
            add((JsonObject(fields + (name to JsonPrimitive(""))).toString() + "\n").encodeToByteArray())
            add((JsonObject(fields + (name to JsonObject(emptyMap()))).toString() + "\n").encodeToByteArray())
        }
        for (name in listOf("terminal", "lost", "advance")) {
            add((JsonObject(fields + (name to JsonPrimitive(""))).toString() + "\n").encodeToByteArray())
            add((JsonObject(fields + (name to JsonObject(emptyMap()))).toString() + "\n").encodeToByteArray())
        }
        add(delta.copy(terminal = true).line())
        add(delta.copy(lost = true).line())
        add(delta.copy(advance = true).line())
        add(delta.copy(agent = "missing", json = null).line())
        add(delta.copy(seq = -1).line())
        add(byteArrayOf(-1, 10))
        add(delta.line().copyOf(20) + byteArrayOf(10))
    }

    private fun blockArchive(file: java.nio.file.Path, damage: ByteArray, mode: Int): java.nio.file.Path? {
        if (mode == 0) return null
        val archive = RejectedHistory(file)
        archive.damaged(damage)
        val blocked = archive.list().single()
        Files.delete(blocked)
        if (mode == 1) Files.createDirectory(blocked)
        else java.io.RandomAccessFile(blocked.resolveSibling("records.rejected-full").toFile(), "rw").use {
            it.setLength(32L * 1024 * 1024)
            return blocked.resolveSibling("records.rejected-full")
        }
        return blocked
    }

    private fun checkDamage(store: DiskHolderRecords, file: java.nio.file.Path, damage: ByteArray) {
        val deferred = readHistory(Files.readAllBytes(file)).filterIsInstance<RecoveryEntry.Damaged>()
        val saved = store.archive.list().filter { Files.isRegularFile(it) && it.toString().endsWith(".base64") }
        assertEquals(1, deferred.size + saved.size)
        val original = deferred.singleOrNull()?.bytes ?: java.util.Base64.getDecoder().decode(Files.readString(saved.single()))
        assertTrue(original.contentEquals(damage))
    }
}
