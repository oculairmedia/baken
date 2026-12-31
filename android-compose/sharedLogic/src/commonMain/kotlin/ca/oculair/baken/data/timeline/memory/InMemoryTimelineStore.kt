package ca.oculair.baken.data.timeline.memory

import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.TimelineBoundedStore
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineDurableCheckpoint
import ca.oculair.baken.data.timeline.TimelineDurableDeleteReason
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.data.timeline.TimelineStoreReader
import ca.oculair.baken.data.timeline.TimelineStoreTransaction
import ca.oculair.baken.data.timeline.TimelineStoredRecord
import ca.oculair.baken.data.timeline.TimelineToolIndexEntry
import ca.oculair.baken.data.timeline.snapshot.TimelineImageBodyWriter
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Session-local ledger. Published snapshots never change; writers stage private maps and share
 * immutable payloads. A 5,000-message conversation stays resident. Beyond 10,000 records or
 * 64 MiB of bodies and evidence across all scopes, the entire write fails rather than evicting
 * a row behind the pager's cursor. Release the store with the session.
 */
internal class InMemoryTimelineStore(
    private val initial: TimelineDurableCheckpoint = TimelineDurableCheckpoint(0, TimelineContinuation.Initial, true),
    private val imageBudget: Int = 32 * 1024 * 1024,
) : TimelineBoundedStore {
    private val mutex = Mutex()
    private val scopes = mutableMapOf<TimelineScope, MemoryLedger>()
    private var first: MemoryLedger? = MemoryLedger(initial, images = MemoryImages(imageBudget))
    private val primary get() = scopes.values.firstOrNull() ?: checkNotNull(first)
    internal val current get() = primary.current
    internal val rows get() = primary.rows
    internal val evidence get() = primary.evidence
    internal var bodyReads = 0
    internal var reads = 0
    internal var puts = 0

    internal fun putEvidence(key: String, value: ByteArray) {
        evidence[key] = value.copyOf()
    }

    private fun ledger(scope: TimelineScope) = scopes.getOrPut(scope) {
        check(scopes.size < MAX_SCOPES) { "Timeline scope limit" }
        first?.also { first = null } ?: MemoryLedger(initial, images = MemoryImages(imageBudget))
    }

    override suspend fun <T> read(scope: TimelineScope, block: suspend TimelineStoreReader.() -> T): T {
        val snapshot = mutex.withLock {
            reads++
            ledger(scope)
        }
        return block(MemoryReader(snapshot) { bodyReads++ })
    }

    override suspend fun <T> transaction(scope: TimelineScope, block: suspend TimelineStoreTransaction.() -> T): T =
        mutex.withLock {
            val staged = ledger(scope).snapshot()
            val transaction = Tx(staged)
            val result = block(transaction)
            check(!transaction.changed || transaction.revisionRequested) { "Changed transaction needs nextRevision" }
            val others = scopes.filterKeys { it != scope }.values
            check(others.sumOf { it.rows.size } + staged.rows.size <= MAX_RECORDS) { "Timeline record limit" }
            check(others.sumOf { it.entries } + staged.entries <= MAX_ENTRIES) { "Timeline index limit" }
            check(others.sumOf { it.bytes } + staged.bytes <= MAX_BYTES) { "Timeline byte limit" }
            currentCoroutineContext().ensureActive()
            scopes[scope] = staged
            result
        }

    private inner class Tx(private val state: MemoryLedger) :
        TimelineStoreTransaction,
        TimelineImageBodyWriter by state.images,
        TimelineStoreReader by MemoryReader(state, { bodyReads++ }) {
        private val tools get() = state.tools
        private val rows get() = state.rows
        private var current: TimelineDurableCheckpoint
            get() = state.current
            set(value) { state.current = value }
        var changed = false
            private set
        var revisionRequested = false
            private set

        override suspend fun putToolCall(entry: TimelineToolIndexEntry) { changed = true; tools.put(entry) }
        override suspend fun setToolSweepGeneration(next: Long) { changed = true; tools.advance(next) }
        override suspend fun put(record: TimelineStoredRecord) {
            changed = true
            puts++
            state.put(record)
        }

        override suspend fun putEvidence(key: String, value: ByteArray) { changed = true; state.evidence(key, value) }
        override suspend fun deleteEvidence(key: String) { changed = true; state.evidence(key, null) }

        override suspend fun cursor(continuation: TimelineContinuation?, hasMore: Boolean) {
            changed = true
            current = current.copy(continuation = continuation, hasMore = hasMore)
        }

        override suspend fun nextRevision(): Long {
            check(current.revision < Long.MAX_VALUE)
            revisionRequested = true
            current = current.copy(revision = current.revision + 1)
            return current.revision
        }

        override suspend fun delete(identity: TimelineMessageId, reason: TimelineDurableDeleteReason) {
            changed = true
            rows.keys.filter { it.identity == identity }.forEach { state.bytes -= rows.remove(it)!!.body.size }
        }
    }
}

private const val MAX_RECORDS = 10_000
private const val MAX_BYTES = 64L * 1024 * 1024
private const val MAX_SCOPES = 128
private const val MAX_ENTRIES = 100_000

/** Creates an ephemeral ledger for one signed-in client. Revoke it before discarding the transport. */
fun memoryTimelineCoordinator(transport: TimelineTransport): CanonicalTimelineCoordinator =
    CanonicalTimelineCoordinator(InMemoryTimelineStore(), transport).apply { recoverPagedImages = true }
