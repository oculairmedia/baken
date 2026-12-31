package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import kotlinx.serialization.json.Json

internal sealed interface RecoveryEntry {
    val bytes: ByteArray
    data class Valid(
        override val bytes: ByteArray, val key: HolderRecordKey, val turn: RequestId?, val seq: Long,
        val advance: Boolean, val records: List<HolderRecord>,
    ) : RecoveryEntry
    data class Damaged(
        override val bytes: ByteArray, val owner: HolderRecordKey?, val turn: RequestId?, val retained: Boolean = false,
    ) : RecoveryEntry
}

internal fun readHistory(bytes: ByteArray): List<RecoveryEntry> = splitHistory(bytes).isolateLegacyPrefixes()

// Earlier compaction could prepend rejected rows before the initial floor for their key.
private fun List<RecoveryEntry>.isolateLegacyPrefixes(): List<RecoveryEntry> {
    val floors = mutableSetOf<HolderRecordKey>()
    return asReversed().map { entry ->
        when {
            entry !is RecoveryEntry.Valid -> entry
            entry.turn == null && !entry.advance -> entry.also { floors.add(it.key) }
            entry.key in floors -> RecoveryEntry.Damaged(entry.bytes, entry.key, entry.turn, true)
            else -> entry
        }
    }.asReversed()
}

private fun splitHistory(bytes: ByteArray): List<RecoveryEntry> = buildList {
    var start = 0
    for (index in bytes.indices) {
        if (bytes[index] != 10.toByte()) continue
        add(readEntry(bytes.copyOfRange(start, index + 1)))
        start = index + 1
    }
    if (start < bytes.size) add(RecoveryEntry.Damaged(bytes.copyOfRange(start, bytes.size), null, null, true))
}

private fun readEntry(bytes: ByteArray): RecoveryEntry {
    var owner: HolderRecordKey? = null
    var turn: RequestId? = null
    return try {
        if (bytes.first() == 0.toByte()) {
            val raw = java.util.Base64.getDecoder().decode(bytes.copyOfRange(1, bytes.lastIndex))
            return RecoveryEntry.Damaged(raw, null, null, true)
        }
        val row = Json.decodeFromString<HolderRecordRow>(bytes.decodeToString(throwOnInvalidSequence = true))
        owner = row.key()
        turn = row.turn?.let(::RequestId)
        row.validate()
        RecoveryEntry.Valid(bytes, owner, turn, row.seq, row.advance, row.payload(turn))
    } catch (_: java.nio.charset.CharacterCodingException) {
        RecoveryEntry.Damaged(bytes, null, null)
    } catch (_: IllegalArgumentException) {
        RecoveryEntry.Damaged(bytes, owner, turn)
    } catch (_: IllegalStateException) {
        RecoveryEntry.Damaged(bytes, owner, turn)
    }
}

private fun HolderRecordRow.payload(id: RequestId?): List<HolderRecord> {
    if (id == null || seq == 0L) return emptyList()
    return when {
        json != null -> listOf(HolderRecord.Delta(seq, id, json))
        lost != null -> {
            require(seq > 1)
            listOf(HolderRecord.Delta(seq - 1, id, lossMarker(id)), HolderRecord.Closed(seq, id, lost))
        }
        else -> listOf(HolderRecord.Closed(seq, id, requireNotNull(terminal)))
    }
}

internal fun HolderRecordRow.valid(bytes: ByteArray): RecoveryEntry.Valid {
    val id = turn?.let(::RequestId)
    return RecoveryEntry.Valid(bytes, key(), id, seq, advance, payload(id))
}
