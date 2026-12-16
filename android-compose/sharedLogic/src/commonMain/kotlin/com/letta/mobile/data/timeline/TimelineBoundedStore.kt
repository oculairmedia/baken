package com.letta.mobile.data.timeline

import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.timeline.snapshot.TimelineScope

/** Signed ledger order, with a deterministic unique tie-break. Never a Double position. */
data class TimelinePageKey(val order: Long, val identity: TimelineMessageId) : Comparable<TimelinePageKey> {
    override fun compareTo(other: TimelinePageKey): Int =
        order.compareTo(other.order).takeIf { it != 0 } ?: identity.value.compareTo(other.identity.value)
}

data class TimelineBodyPointer(val value: String, val encodedBytes: Long) {
    init { require(value.isNotBlank()); require(encodedBytes >= 0) }
}

data class TimelineLedgerMetadata(
    val key: TimelinePageKey,
    val body: TimelineBodyPointer,
    val contentType: String,
    val revision: Long,
)

sealed interface TimelineReadPosition {
    data object Tail : TimelineReadPosition
    data class Before(val key: TimelinePageKey) : TimelineReadPosition
    data class After(val key: TimelinePageKey) : TimelineReadPosition
    data class Around(val key: TimelinePageKey) : TimelineReadPosition
}

data class TimelineMetadataPage(
    val rows: List<TimelineLedgerMetadata>,
    val older: TimelinePageKey?,
    val newer: TimelinePageKey?,
    val revision: Long,
)

data class TimelineSettledRow(
    val key: TimelinePageKey,
    val contentType: String,
    val message: UiMessage,
    val revision: Long,
) {
    val id: TimelineMessageId get() = key.identity
}

/** Counters describe actual work, including rejected/filtered bodies, not just returned values. */
data class TimelineDecodedRows(
    val rows: List<TimelineSettledRow>,
    val decodedBytes: Long,
    val projectedMessages: Int,
)

enum class TimelineDurableDeleteReason { UserDeletion, ConversationDeletion, AccountRemoval }

/**
 * Platform-owned indexed storage. Reads must enforce budgets BEFORE decoding, not truncate afterward.
 * A transaction atomically commits ledger bodies, exact evidence, cursor and revision or commits none.
 * The callback must not escape, and a cancelled transaction must roll back. Revision is scope-local,
 * strictly increasing, durable across restart, with explicit failure at Long exhaustion.
 * Paging drop/release has deliberately no storage operation here.
 */
interface TimelineBoundedStore {
    suspend fun readMetadata(scope: TimelineScope, position: TimelineReadPosition, maxRows: Int): TimelineMetadataPage
    suspend fun decode(scope: TimelineScope, rows: List<TimelineLedgerMetadata>, budget: TimelinePageBudget): TimelineDecodedRows
    suspend fun locate(scope: TimelineScope, identity: TimelineMessageId): TimelinePageKey?
    suspend fun <T> transaction(scope: TimelineScope, block: suspend TimelineStoreTransaction.() -> T): T
}

interface TimelineStoreTransaction {
    suspend fun evidence(identity: TimelineMessageId): ByteArray?
    /** At most one targeted historical body per evidence decision, bounded before decoding. */
    suspend fun body(identity: TimelineMessageId, maxBytes: Long): TimelineEvent.Confirmed?
    suspend fun put(record: TimelineCanonicalRecord)
    suspend fun cursor(continuation: TimelineContinuation?, hasMore: Boolean)
    suspend fun nextRevision(): Long
    suspend fun delete(identity: TimelineMessageId, reason: TimelineDurableDeleteReason)
}

data class TimelineCanonicalRecord(
    val remote: TimelineRemoteRecord,
    val canonical: TimelineEvent.Confirmed,
    val render: UiMessage,
    val contentType: String,
    val evidence: ByteArray,
)

/** Exact historical parity is supplied by .4; identity-only helper checkpoints are insufficient. */
fun interface TimelineEvidencePort {
    suspend fun merge(transaction: TimelineStoreTransaction, incoming: TimelineRemoteRecord): TimelineEvidenceDecision
}

sealed interface TimelineEvidenceDecision {
    data class Write(val record: TimelineCanonicalRecord) : TimelineEvidenceDecision
    data object Unchanged : TimelineEvidenceDecision
    data class Unavailable(val reason: String) : TimelineEvidenceDecision
}
