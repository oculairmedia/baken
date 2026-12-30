package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import kotlinx.serialization.Serializable

@Serializable
internal data class HolderRecordRow(
    val agent: String,
    val conversation: String,
    val epoch: ULong,
    val turn: String? = null,
    val seq: Long = 0,
    val json: String? = null,
    val terminal: Boolean? = null,
    val advance: Boolean = false,
    // A damaged turn ends with a marker and a closure. Both fit in the reserved closure bytes.
    val lost: Boolean? = null,
) {
    fun key() = HolderRecordKey(AgentId(agent), ConversationId(conversation), epoch)
    fun closure(seq: Long, terminal: Boolean) = copy(seq = seq, terminal = terminal)
    fun validate() {
        require(seq in 0 until Long.MAX_VALUE)
        val payloads = listOfNotNull(json, terminal, lost).size
        if (turn == null || seq == 0L) require(payloads == 0)
        else require(payloads == 1 && !advance)
    }

    fun record(): HolderRecord {
        val id = RequestId(checkNotNull(turn))
        return if (json != null) HolderRecord.Delta(seq, id, json) else HolderRecord.Closed(seq, id, requireNotNull(terminal))
    }

    companion object {
        fun start(key: HolderRecordKey, turn: RequestId) = HolderRecordRow(key.agent.value, key.conversation.value, key.epoch, turn.value)
        fun delta(key: HolderRecordKey, turn: RequestId, seq: Long, json: String) = start(key, turn).copy(seq = seq, json = json)
        fun watermark(key: HolderRecordKey, seq: Long) = HolderRecordRow(key.agent.value, key.conversation.value, key.epoch, seq = seq)
    }
}

internal class HolderRecordState(private val closedLimit: Int) {
    val records = mutableListOf<HolderRecord>()
    val open = mutableMapOf<RequestId, Long>()
    val closed = mutableMapOf<RequestId, HolderRecord.Closed>()
    var garbageBytes = 0L
        private set
    var watermark = 0L
        private set
    var next = 1L
        private set

    fun add(row: HolderRecordRow): HolderRecord {
        val record = row.record()
        check(record.seq <= watermark || record.seq == next)
        if (record is HolderRecord.Closed) {
            closed[record.turn] = record
            if (closed.size > closedLimit) closed.remove(closed.keys.first())
        }
        if (record.seq > watermark) {
            next++
            records.add(record)
        }
        return record
    }

    fun acknowledge(key: HolderRecordKey, seq: Long, bytes: Long) {
        check(seq in watermark until next)
        watermark = seq
        val consumed = records.takeWhile { it.seq <= seq }
        val discarded = consumed.filter { it is HolderRecord.Delta || it.turn !in closed }
        garbageBytes += bytes + discarded.sumOf { it.row(key).line().size.toLong() }
        records.subList(0, consumed.size).clear()
    }

    fun resetGarbage() { garbageBytes = 0 }

    fun recover(row: HolderRecordRow): Long {
        row.lost?.let { terminal ->
            val id = RequestId(requireNotNull(row.turn))
            require(row.seq > 1 && row.seq - 1 >= next)
            val marker = HolderRecordRow.delta(row.key(), id, row.seq - 1, lossMarker(id))
            recover(marker)
            return recover(row.copy(lost = null, terminal = terminal))
        }
        return recoverSingle(row)
    }

    private fun recoverSingle(row: HolderRecordRow): Long {
        if (row.advance) {
            acknowledge(row.key(), row.seq, row.line().size.toLong())
            return 0
        }
        val turn = row.turn ?: run {
            watermark = row.seq
            next = watermark + 1
            return 0
        }
        val id = RequestId(turn)
        if (row.seq == 0L) {
            val room = row.closure(Long.MAX_VALUE, false).line().size.toLong()
            open[id] = room
            return room
        }
        row.record()
        if (row.seq > next) next = row.seq
        add(row)
        return if (row.terminal != null) -(open.remove(id) ?: 0L) else 0L
    }

    fun compacted(key: HolderRecordKey, floor: Long): Sequence<HolderRecordRow> = sequence {
        if (floor > 0) yield(HolderRecordRow.watermark(key, floor))
        for (record in closed.values) if (record.seq <= floor) yield(record.row(key))
        for (turn in open.keys) yield(HolderRecordRow.start(key, turn))
        yieldAll(pendingRows(key, floor))
    }

    private fun pendingRows(key: HolderRecordKey, floor: Long): Sequence<HolderRecordRow> = sequence {
        val pending = records.asSequence().dropWhile { it.seq <= floor }.iterator()
        while (pending.hasNext()) {
            val record = pending.next()
            if (record.isLossMarker() && pending.hasNext()) {
                val end = pending.next()
                val paired = end is HolderRecord.Closed && record.turn == end.turn
                if (!paired) yield(record.row(key))
                val row = end.row(key)
                yield(if (paired) row.copy(lost = row.terminal, terminal = null) else row)
            } else yield(record.row(key))
        }
    }
}

internal fun HolderRecord.row(key: HolderRecordKey): HolderRecordRow = when (this) {
    is HolderRecord.Delta -> HolderRecordRow.delta(key, turn, seq, json)
    is HolderRecord.Closed -> HolderRecordRow.start(key, turn).closure(seq, terminalObserved)
}

private fun HolderRecord?.isLossMarker() = this is HolderRecord.Delta && json == lossMarker(turn)
