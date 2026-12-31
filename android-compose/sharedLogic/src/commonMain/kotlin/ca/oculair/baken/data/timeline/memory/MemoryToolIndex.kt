package ca.oculair.baken.data.timeline.memory

import ca.oculair.baken.data.timeline.TimelineToolIndexEntry
/** Copy-on-transaction tool state used by the session ledger. */
internal class MemoryToolIndex(
    val entries: MutableMap<String, TimelineToolIndexEntry> = mutableMapOf(),
    var generation: Long = 0,
) {
    fun snapshot() = MemoryToolIndex(entries.toMutableMap(), generation)
    fun unresolved(after: String?, limit: Int): List<TimelineToolIndexEntry> {
        require(limit in 1..128)
        val selected = mutableListOf<TimelineToolIndexEntry>()
        entries.values.asSequence()
            .filter { it.owner != null && !it.returned && (after == null || it.callId > after) }
            .forEach { entry ->
                val index = selected.binarySearchBy(entry.callId) { it.callId }.inv()
                if (index < limit) {
                    selected.add(index, entry)
                    if (selected.size > limit) selected.removeAt(limit)
                }
            }
        return selected
    }
    fun put(entry: TimelineToolIndexEntry) {
        require(entry.callId.isNotBlank())
        entries[entry.callId] = entry
    }
    fun advance(next: Long) { require(next > generation); generation = next }
}
