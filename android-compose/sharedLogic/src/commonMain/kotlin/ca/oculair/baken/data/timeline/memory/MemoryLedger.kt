package ca.oculair.baken.data.timeline.memory

import ca.oculair.baken.data.timeline.TimelineDurableCheckpoint
import ca.oculair.baken.data.timeline.TimelinePageKey
import ca.oculair.baken.data.timeline.TimelineStoredRecord
/** One scope’s state, copied before mutation. */
internal class MemoryLedger(
    var current: TimelineDurableCheckpoint,
    val rows: MutableMap<TimelinePageKey, TimelineStoredRecord> = mutableMapOf(),
    val evidence: MutableMap<String, ByteArray> = mutableMapOf(),
    val tools: MemoryToolIndex = MemoryToolIndex(),
) {
    val index get() = MemoryPageIndex(rows)
    val entries get() = evidence.size + tools.entries.size
    val bytes get() = rows.values.sumOf { it.body.size.toLong() } + evidence.values.sumOf { it.size.toLong() }
    fun snapshot() = MemoryLedger(current, rows.toMutableMap(), evidence.toMutableMap(), tools.snapshot())
}
