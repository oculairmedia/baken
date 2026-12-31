package ca.oculair.baken.data.timeline.memory

import ca.oculair.baken.data.timeline.TimelineDurableCheckpoint
import ca.oculair.baken.data.timeline.TimelinePageKey
import ca.oculair.baken.data.timeline.TimelineStoredRecord
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf

/** One scope’s state, copied before mutation. */
internal class MemoryLedger(
    var current: TimelineDurableCheckpoint,
    val rows: PersistentMap.Builder<TimelinePageKey, TimelineStoredRecord> =
        persistentMapOf<TimelinePageKey, TimelineStoredRecord>().builder(),
    val evidence: PersistentMap.Builder<String, ByteArray> = persistentMapOf<String, ByteArray>().builder(),
    val images: MemoryImages,
    var bytes: Long = 0,
    val tools: MemoryToolIndex = MemoryToolIndex(),
    private var sequence: Long = 0,
) {
    val index get() = MemoryPageIndex(rows)
    val entries get() = evidence.size + tools.entries.size
    fun snapshot() = MemoryLedger(
        current, rows.build().builder(), evidence.build().builder(), images.snapshot(), bytes, tools.snapshot(), sequence,
    )

    fun put(record: TimelineStoredRecord) {
        val key = rows[record.key]?.key ?: record.key.inSequence(++sequence)
        val previous = rows.put(key, record.copy(key = key, body = record.body.copyOf()))
        bytes += record.body.size - (previous?.body?.size ?: 0)
    }

    fun evidence(key: String, value: ByteArray?) {
        val previous = if (value == null) evidence.remove(key) else evidence.put(key, value.copyOf())
        bytes += (value?.size ?: 0) - (previous?.size ?: 0)
    }
}
