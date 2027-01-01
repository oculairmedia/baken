package ca.oculair.baken.data.timeline.memory

import ca.oculair.baken.data.timeline.TimelineBodyPointer
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.data.timeline.TimelineReadPosition
import ca.oculair.baken.data.timeline.TimelineStoreReader
import ca.oculair.baken.data.timeline.snapshot.TimelineImageBodyReader

/** Read-only view over one published or staged scope. */
internal class MemoryReader(private val state: MemoryLedger, private val onBodyRead: () -> Unit) :
    TimelineStoreReader, TimelineImageBodyReader by state.images {
    private val tools get() = state.tools
    private val rows get() = state.rows
    private val evidence get() = state.evidence
    private val current get() = state.current

    override suspend fun toolCall(callId: ToolLookupKey) = tools.entries[callId]
    override suspend fun unresolvedTools(afterCallId: ToolLookupKey?, maxRows: Int) = tools.unresolved(afterCallId, maxRows)
    override suspend fun toolSweepGeneration() = tools.generation
    override suspend fun checkpoint() = current
    override suspend fun locate(identity: TimelineMessageId) = rows.keys.singleOrNull { it.identity == identity }

    override suspend fun metadata(position: TimelineReadPosition, maxRows: Int) =
        state.index.page(position, maxRows, current.revision)

    override suspend fun body(pointer: TimelineBodyPointer, offset: Long, maxBytes: Int): ByteArray {
        require(maxBytes in 0..65_536)
        onBodyRead()
        val bytes = rows.values.single { it.key.identity.value == pointer.value }.body
        require(offset in 0..bytes.size.toLong())
        return bytes.copyOfRange(offset.toInt(), minOf(bytes.size.toLong(), offset + maxBytes).toInt())
    }

    override suspend fun evidence(key: String, maxBytes: Int): ByteArray? =
        evidence[key]?.also { check(it.size <= maxBytes) }?.copyOf()
}

/** The timeline reader contract exposes the exact persisted tool key. */
private typealias ToolLookupKey = String
