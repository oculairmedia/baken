package ca.oculair.baken.data.timeline.memory

import ca.oculair.baken.data.timeline.TimelineBodyPointer
import ca.oculair.baken.data.timeline.TimelineLedgerMetadata
import ca.oculair.baken.data.timeline.TimelineMetadataPage
import ca.oculair.baken.data.timeline.TimelinePageKey
import ca.oculair.baken.data.timeline.TimelineReadPosition
import ca.oculair.baken.data.timeline.TimelineStoredRecord
/** Select only the requested metadata; payloads remain in the ledger. */
internal class MemoryPageIndex(private val rows: Map<TimelinePageKey, TimelineStoredRecord>) {
    fun page(position: TimelineReadPosition, limit: Int, revision: Long): TimelineMetadataPage {
        require(limit in 1..MAX_PAGE_ROWS)
        val keys = when (position) {
            TimelineReadPosition.Tail -> before(null, limit)
            is TimelineReadPosition.Before -> before(position.key, limit)
            is TimelineReadPosition.After -> after(position.key, limit)
            is TimelineReadPosition.Around -> around(position.key, limit)
        }
        return TimelineMetadataPage(
            keys.map { metadata(it, revision) },
            keys.firstOrNull()?.takeIf { first -> rows.keys.any { it < first } },
            keys.lastOrNull()?.takeIf { last -> rows.keys.any { it > last } },
            revision,
        )
    }

    private fun metadata(key: TimelinePageKey, revision: Long): TimelineLedgerMetadata {
        val record = rows.getValue(key)
        val pointer = TimelineBodyPointer(key.identity.value, record.body.size.toLong())
        return TimelineLedgerMetadata(key, pointer, record.contentType, revision)
    }

    private fun around(key: TimelinePageKey, limit: Int): List<TimelinePageKey> {
        val left = before(key, (limit - 1) / 2)
        val exact = listOfNotNull(key.takeIf(rows::containsKey))
        return left + exact + after(key, limit - left.size - exact.size)
    }

    private fun before(key: TimelinePageKey?, limit: Int) =
        select(limit, reverseOrder()) { key == null || it < key }.asReversed()

    private fun after(key: TimelinePageKey, limit: Int) = select(limit, naturalOrder()) { it > key }

    private fun select(
        limit: Int,
        order: Comparator<TimelinePageKey>,
        matches: (TimelinePageKey) -> Boolean,
    ): List<TimelinePageKey> {
        if (limit == 0) return emptyList()
        val selected = mutableListOf<TimelinePageKey>()
        rows.keys.asSequence().filter(matches).forEach { key ->
            val index = selected.binarySearch(key, order).inv()
            if (index < limit) {
                selected.add(index, key)
                if (selected.size > limit) selected.removeAt(limit)
            }
        }
        return selected
    }
}

private const val MAX_PAGE_ROWS = 128
