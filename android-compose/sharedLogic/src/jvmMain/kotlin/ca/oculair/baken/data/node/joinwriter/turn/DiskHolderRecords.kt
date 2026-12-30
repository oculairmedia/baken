package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.controller.node.iroh.feed.notice.HolderHistoryText
import ca.oculair.baken.data.controller.node.iroh.deltaEndsRun
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.node.carrier.turn.HolderRecordSource
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal class HolderRecordCapacity : IllegalStateException("holder record capacity reached")

internal class DiskHolderRecords(
    private val file: Path,
    private val maxBytes: Long = 32L * 1024 * 1024,
    private val closedLimit: Int = 1024,
) : HolderRecordSource {
    private val states = mutableMapOf<HolderRecordKey, HolderRecordState>()
    internal var appendForces = 0L
        private set
    internal val revision = MutableStateFlow(0L)
    private val retryFile = file.resolveSibling("${file.fileName}.retries")
    private var retries = if (Files.notExists(retryFile)) emptyMap() else
        Json.decodeFromString<Map<String, Int>>(Files.readString(retryFile))
    val archive = RejectedHistory(file)
    private val refused = mutableMapOf<HolderRecordKey, Pair<String, Long>>()
    private val interrupted = mutableMapOf<HolderRecordKey, MutableSet<RequestId>>()
    private var size = 0L
    private var reserved = 0L

    private val storage = RecordFile()

    init {
        storage.recover()
        states.forEach { (key, state) ->
            val terminalTurns = state.records.filterIsInstance<HolderRecord.Delta>().filter { hasTerminal(it.json) }.map { it.turn }.toSet()
            state.open.keys.toList().forEach { close(key, it, it in terminalTurns) }
        }
    }

    @Synchronized
    fun begin(key: HolderRecordKey, turn: RequestId) {
        val state = states.getOrPut(key, { HolderRecordState(closedLimit) })
        check(turn !in state.closed && turn !in state.open)
        val marker = HolderRecordRow.start(key, turn)
        val room = marker.closure(Long.MAX_VALUE, false).line().size.toLong()
        storage.persist(marker, room)
        state.open[turn] = room
        reserved += room
    }

    @Synchronized
    override fun append(key: HolderRecordKey, turn: RequestId, json: String): HolderRecord {
        val state = states.getOrPut(key, { HolderRecordState(closedLimit) })
        if (turn !in state.open) begin(key, turn)
        val row = HolderRecordRow.delta(key, turn, state.next, json)
        storage.persist(row)
        return state.add(row).also { revision.value++ }
    }

    @Synchronized
    override fun close(key: HolderRecordKey, turn: RequestId, terminalObserved: Boolean): HolderRecord {
        val state = states.getOrPut(key, { HolderRecordState(closedLimit) })
        state.closed[turn]?.let { return it }
        val row = HolderRecordRow.start(key, turn).closure(state.next, terminalObserved)
        val room = state.open[turn] ?: 0L
        try {
            storage.persist(row, -room)
        } catch (failure: java.io.IOException) {
            interrupted.getOrPut(key) { mutableSetOf() }.add(turn)
            revision.value++
            throw failure
        }
        reserved -= room
        state.open.remove(turn)
        return state.add(row).also { revision.value++ }
    }

    @Synchronized
    override fun after(key: HolderRecordKey, seq: Long, limit: Int): List<HolderRecord> {
        require(limit >= 0)
        return states[key]?.records?.asSequence()?.filter { it.seq > seq }?.take(limit)?.toList().orEmpty()
    }

    @Synchronized
    override fun acknowledged(key: HolderRecordKey, seq: Long) {
        val state = states[key] ?: return
        if (seq <= state.watermark) return
        require(seq < state.next)
        val marker = HolderRecordRow.watermark(key, seq).copy(advance = true)
        val bytes = marker.line().size.toLong()
        try {
            storage.persist(marker)
        } catch (_: HolderRecordCapacity) {
            storage.compact(key, seq)
            state.acknowledge(key, seq, 0)
            states.values.forEach { it.resetGarbage() }
            revision.value++
            return
        }
        state.acknowledge(key, seq, bytes)
        if (states.values.sumOf { it.garbageBytes } > size / 2) storage.compact()
        revision.value++
    }

    @Synchronized
    fun acceptCommit(key: HolderRecordKey, seq: Long): Boolean {
        val state = states[key] ?: return seq == 0L
        if (seq >= state.next) return false
        acknowledged(key, seq)
        return true
    }

    @Synchronized
    fun pendingKeys(): List<HolderRecordKey> {
        interrupted.forEach { (key, turns) -> turns.forEach { close(key, it, false) } }
        interrupted.clear()
        val pending = states.keys.filter { it !in refused && states.getValue(it).records.isNotEmpty() }
        return pending.filterNot { key ->
            val exhausted = retries.getOrDefault(retryId(key), 0) >= 3
            if (exhausted) refuse(key)
            exhausted && key in refused
        }
    }

    private val retryId: (HolderRecordKey) -> String = { key ->
        Json.encodeToString(HolderRecordRow.watermark(key, states.getValue(key).records.first().seq))
    }

    @Synchronized
    fun retryOrRefuse(key: HolderRecordKey) {
        val id = retryId(key)
        val count = (retries.getOrDefault(id, 0) + 1).coerceAtMost(3)
        val next = states.keys.filter { states.getValue(it).records.isNotEmpty() }.map(retryId).toSet()
        val saved = retries.filterKeys { it in next } + (id to count)
        AtomicJsonFile.write(retryFile, Json.encodeToString(saved), requireAtomic = true)
        retries = saved
        if (count >= 3) refuse(key)
    }

    @Synchronized
    fun refuse(key: HolderRecordKey): Boolean {
        if (key in refused) return false
        val records = states.getValue(key).records
        val id = archive.save(key, records) ?: return false
        refused[key] = id to records.last().seq
        revision.value++
        return true
    }

    val notices get() = synchronized(this) { refused.toMap() }

    @Synchronized
    fun confirmed(key: HolderRecordKey, seq: Long) {
        acknowledged(key, seq)
        refused.remove(key)
        revision.value++
    }

    internal val retrying = java.util.concurrent.ConcurrentHashMap.newKeySet<HolderRecordKey>()

    val checkpointFailure: (AgentId) -> String = { agent ->
        synchronized(this) {
            val action = when {
                retrying.any { it.agent == agent } -> "retry"
                refused.keys.any { it.agent == agent } -> "connect"
                else -> "wait"
            }
            archive.blocked ?: HolderHistoryText().text(action)
        }
    }

    @Synchronized
    fun quarantine(key: HolderRecordKey, seq: Long) {
        val state = states.getValue(key)
        val row = state.records.find { it.seq == seq } as? HolderRecord.Delta ?: return retryOrRefuse(key)
        val id = archive.save(key, listOf(row)) ?: return
        val marker = row.copy(json = markerText(id))
        if (row == marker || row.json.contains("notice-")) return retryOrRefuse(key)
        storage.compact(replacements = key to mapOf(seq to marker))
        state.records[state.records.indexOf(row)] = marker
        revision.value++
    }

    @Synchronized
    private fun commitProgress(agent: AgentId): CommitProgress {
        val belonging = states.filterKeys { it.agent == agent }.values
        return CommitProgress(
            belonging.sumOf { it.watermark },
            belonging.none { it.open.isNotEmpty() || it.records.isNotEmpty() } && archive.flushDamage(),
        )
    }

    suspend fun awaitCommitted(agent: AgentId, timeoutMs: Long, idleMs: Long = COMMIT_IDLE_MS): Boolean {
        if (commitProgress(agent).settled) return true
        return withTimeoutOrNull(timeoutMs) { revision.awaitProgress(idleMs) { commitProgress(agent) } } ?: false
    }

    @Synchronized
    fun retireBefore(agent: AgentId, epoch: ULong) {
        val retired = states.filter { (key, state) ->
            key.agent == agent && key.epoch < epoch && state.open.isEmpty() && state.records.isEmpty()
        }.keys
        if (retired.isEmpty()) return
        storage.compact(excluding = retired)
        states.keys.removeAll(retired)
    }

    internal var compactions = 0
        private set

    private inner class RecordFile {
        fun compact(
            advancing: HolderRecordKey? = null,
            watermark: Long = 0,
            excluding: Set<HolderRecordKey> = emptySet(),
            replacements: Pair<HolderRecordKey, Map<Long, HolderRecord.Delta>>? = null,
        ) {
            val text = buildString {
                states.forEach { (key, state) ->
                    if (key in excluding) return@forEach
                    val floor = if (key == advancing) watermark else state.watermark
                    val interrupted = replacements?.takeIf { it.first == key }?.second.orEmpty()
                    state.compacted(key, floor).forEach { row ->
                        val saved = interrupted[row.seq]?.let { it.row(key) } ?: row
                        append(saved.line().decodeToString())
                    }
                }
            }
            val bytes = archive.withDeferredDamage(text.encodeToByteArray())
            AtomicJsonFile.writeBytes(file, bytes, requireAtomic = true)
            size = bytes.size.toLong()
            states.values.forEach { it.resetGarbage() }
            compactions++
        }

        fun persist(row: HolderRecordRow, reservation: Long = 0) {
            val bytes = row.line()
            if (size + bytes.size + reserved + reservation > maxBytes) throw HolderRecordCapacity()
            val fresh = Files.notExists(file)
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.position(size)
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
                appendForces++
            }
            if (fresh && AtomicJsonFile.directorySyncSupported) AtomicJsonFile.syncDirectory(file.toAbsolutePath().parent)
            size += bytes.size
        }

        fun recover() {
            if (Files.notExists(file)) return
            check(Files.size(file) <= maxBytes)
            val bytes = Files.readAllBytes(file)
            val end = bytes.indexOfLast { it == '\n'.code.toByte() } + 1
            val damaged = mutableMapOf<HolderRecordKey, RequestId>()
            for (line in bytes.completeRows(end)) {
                val row = decodeRow(line)
                if (row == null || !recoverLine(row)) retainDamage(line, row, damaged)
            }
            if (end != bytes.size) FileChannel.open(file, StandardOpenOption.WRITE).use { it.truncate(end.toLong()).force(true) }
            size = end.toLong()
            damaged.forEach { (key, turn) ->
                if (turn in states.getValue(key).open) closeDamaged(key, turn)
            }
        }

        private fun closeDamaged(key: HolderRecordKey, turn: RequestId) {
            val state = states.getValue(key)
            val end = HolderRecordRow.start(key, turn).copy(seq = state.next + 1, lost = false)
            val room = state.open.getValue(turn)
            persist(end, -room)
            reserved += state.recover(end)
        }

        private fun retainDamage(line: ByteArray, row: HolderRecordRow?, damaged: MutableMap<HolderRecordKey, RequestId>) {
            ca.oculair.baken.util.Telemetry.event("HolderRecords", "row.damaged", level = ca.oculair.baken.util.Telemetry.Level.WARN)
            archive.retain(line)
            if (row == null) {
                states.forEach { (key, state) -> state.open.keys.firstOrNull()?.let { damaged[key] = it } }
            } else {
                row.turn?.let { damaged[row.key()] = RequestId(it) }
            }
        }

        private fun decodeRow(line: ByteArray): HolderRecordRow? = try {
            Json.decodeFromString<HolderRecordRow>(line.decodeToString(throwOnInvalidSequence = true))
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun recoverLine(row: HolderRecordRow): Boolean = try {
            row.validate()
            val state = states.getOrPut(row.key()) { HolderRecordState(closedLimit) }
            reserved += state.recover(row)
            true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

}

internal fun HolderRecordRow.line(): ByteArray = (Json.encodeToString(this) + "\n").encodeToByteArray()

private fun ByteArray.completeRows(end: Int): Sequence<ByteArray> = sequence {
    var start = 0
    for (index in 0 until end) {
        if (this@completeRows[index] != '\n'.code.toByte()) continue
        yield(this@completeRows.copyOfRange(start, index + 1))
        start = index + 1
    }
}

private fun hasTerminal(json: String): Boolean {
    val body = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return false
    return deltaEndsRun(body)
}

private data class CommitProgress(val watermark: Long, val settled: Boolean)
internal const val COMMIT_IDLE_MS = 10_000L

private suspend fun MutableStateFlow<Long>.awaitProgress(idleMs: Long, progress: () -> CommitProgress): Boolean {
    var current = progress()
    while (!current.settled) {
        val previous = current
        withTimeoutOrNull(idleMs) {
            first {
                current = progress()
                current.settled || current.watermark > previous.watermark
            }
        } ?: return false
    }
    return true
}

private fun markerText(id: String): String {
    val text = HolderHistoryText().run { text("notice", text("other")) }
    return """{"message_type":"assistant_message","logical_message_id":"notice-$id","text":"$text"}"""
}

internal fun lossMarker(turn: RequestId): String = markerText(java.util.UUID.nameUUIDFromBytes(turn.value.encodeToByteArray()).toString())
