package com.letta.mobile.data.timeline

import com.letta.mobile.data.timeline.snapshot.StoredTimelineEvent
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import com.letta.mobile.data.timeline.snapshot.TimelineSnapshotCodec
import com.letta.mobile.data.timeline.snapshot.toConfirmedTimelineEvent
import com.letta.mobile.data.timeline.snapshot.toStoredTimelineEvent

/** Retry the same page/frame after resolving this condition; the transaction has not committed. */
class TimelineMergeUnavailable(val identity: TimelineMessageId, val reason: String) :
    IllegalStateException("Canonical merge unavailable for ${identity.value}: $reason")

/** Exact terminal ownership and stable indexed positions, with no history-wide materialization. */
class TimelineExactCanonicalWriter(
    private val scope: TimelineScope,
    private val maxHistoricalBytes: Int,
    private val maxCorrectionBytes: Int = 2 * 1024 * 1024,
) : TimelineCanonicalWriter {
    init { require(maxHistoricalBytes > 0); require(maxCorrectionBytes > 0) }

    override suspend fun merge(transaction: TimelineStoreTransaction, record: TimelineRemoteRecord): Boolean {
        val incoming = record.message.toTimelineEvent(0.0)
        if (incoming != null) return mergeEvent(transaction, incoming)
        // Opaque protocol records must survive even when the current renderer cannot project them.
        val key = transaction.locate(record.identity) ?: TimelinePageKey(
            record.message.date?.let(::parseTimelineInstantOrNull)?.let {
                timelineInstantDurationMillis(parseTimelineInstant("1970-01-01T00:00:00Z"), it)
            } ?: 0, record.identity,
        )
        val bytes = TimelineSnapshotCodec.json.encodeToString(com.letta.mobile.data.model.LettaMessage.serializer(), record.message).encodeToByteArray()
        transaction.put(TimelineStoredRecord(key, "application/vnd.letta.message+json;version=1", bytes))
        return true
    }

    suspend fun mergeEvent(transaction: TimelineStoreTransaction, incoming: TimelineEvent.Confirmed): Boolean {
        val identity = canonicalIdentity(transaction, incoming.serverId, incoming.otid)
        // Once deferred, preserve arrival order even if a later update would fit the budget.
        if (transaction.deferredCorrectionCount(identity) > 0) return defer(transaction, identity, incoming)
        return mergeReadyEvent(transaction, incoming, identity)
    }

    private suspend fun mergeReadyEvent(
        transaction: TimelineStoreTransaction,
        incoming: TimelineEvent.Confirmed,
        identity: TimelineMessageId,
    ): Boolean {
        val ownerKey = "terminal/server/${identity.value}"
        val ownerBytes = transaction.evidence(ownerKey, 64 * 1024)
        val owner = ownerBytes?.let {
            TimelineSnapshotCodec.json.decodeFromString(TerminalOwnershipEvidence.serializer(), it.decodeToString())
        }
        val key = transaction.locate(identity) ?: TimelinePageKey(
            timelineInstantDurationMillis(parseTimelineInstant("1970-01-01T00:00:00Z"), incoming.date), identity,
        )
        val old = transaction.metadata(TimelineReadPosition.Around(key), 1).rows.singleOrNull { it.key == key }
        var historical: TimelineEvent.Confirmed? = null
        if (old != null) {
            if (old.body.encodedBytes > maxHistoricalBytes) return defer(transaction, identity, incoming)
            val bytes = ByteArray(old.body.encodedBytes.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val chunk = transaction.body(old.body, offset.toLong(), minOf(1024 * 1024, bytes.size - offset))
                if (chunk.isEmpty() || chunk.size > bytes.size - offset) throw TimelineMergeUnavailable(identity, "incomplete_historical_body")
                chunk.copyInto(bytes, offset)
                offset += chunk.size
            }
            historical = TimelineSnapshotCodec.json.decodeFromString(StoredTimelineEvent.serializer(), bytes.decodeToString()).toConfirmedTimelineEvent()
        }
        val merged = if (owner != null) {
            when (val decision = mergeOwnedTerminal(scope, owner, incoming, maxHistoricalBytes.toLong(),
                TerminalHistoricalBodyReader { _, _, _ -> historical })) {
                is TerminalEvidenceDecision.Changed -> decision.event
                TerminalEvidenceDecision.Unchanged -> return false
                is TerminalEvidenceDecision.Unavailable -> throw TimelineMergeUnavailable(identity, decision.reason)
            }
        } else historical?.let { TimelineHydrationReducer.mergeRicherEventFacts(incoming, it).copy(position = it.position, otid = it.otid) } ?: incoming
        if (merged == historical) return false
        val canonical = merged.copy(serverId = identity.value)
        val bytes = TimelineSnapshotCodec.json.encodeToString(StoredTimelineEvent.serializer(), canonical.toStoredTimelineEvent()).encodeToByteArray()
        if (canonical.otid.isNotBlank()) transaction.putEvidence("identity/otid/${canonical.otid}", identity.value.encodeToByteArray())
        transaction.put(TimelineStoredRecord(key, "application/vnd.letta.timeline-event+json;version=1", bytes))
        if (merged.messageType == TimelineMessageType.ASSISTANT) {
            val evidence = TerminalOwnershipEvidence.checkpoint(scope, canonical)
            transaction.putEvidence(ownerKey, TimelineSnapshotCodec.json.encodeToString(TerminalOwnershipEvidence.serializer(), evidence).encodeToByteArray())
        }
        return true
    }

    private suspend fun defer(
        transaction: TimelineStoreTransaction,
        identity: TimelineMessageId,
        incoming: TimelineEvent.Confirmed,
    ): Boolean {
        val prefix = "correction/${identity.value}/"
        val end = transaction.evidence(prefix + "end", 32)?.decodeToString()?.toLong() ?: 0L
        check(end < Long.MAX_VALUE)
        val bytes = TimelineSnapshotCodec.json.encodeToString(
            StoredTimelineEvent.serializer(), incoming.toStoredTimelineEvent(),
        ).encodeToByteArray()
        if (bytes.size > maxCorrectionBytes) throw TimelineMergeUnavailable(identity, "incoming_correction_budget")
        transaction.putEvidence(prefix + end, bytes)
        transaction.putEvidence(prefix + "end", (end + 1).toString().encodeToByteArray())
        return true
    }

    /** Replay one durable correction atomically with a caller-selected decode budget. No skipping. */
    suspend fun resolveNext(transaction: TimelineStoreTransaction, identity: TimelineMessageId): Boolean {
        if (transaction.deferredCorrectionCount(identity) == 0L) return false
        val prefix = "correction/${identity.value}/"
        val start = transaction.evidence(prefix + "start", 32)?.decodeToString()?.toLong() ?: 0L
        val key = transaction.locate(identity) ?: throw TimelineMergeUnavailable(identity, "missing_historical_body")
        val old = transaction.metadata(TimelineReadPosition.Around(key), 1).rows.single { it.key == key }
        if (old.body.encodedBytes > maxHistoricalBytes) throw TimelineMergeUnavailable(identity, "historical_body_budget")
        val bytes = transaction.evidence(prefix + start, maxHistoricalBytes)
            ?: throw TimelineMergeUnavailable(identity, "missing_deferred_correction")
        val incoming = TimelineSnapshotCodec.json.decodeFromString(
            StoredTimelineEvent.serializer(), bytes.decodeToString(),
        ).toConfirmedTimelineEvent()
        mergeReadyEvent(transaction, incoming, identity)
        transaction.deleteEvidence(prefix + start)
        transaction.putEvidence(prefix + "start", (start + 1).toString().encodeToByteArray())
        return true
    }

    internal suspend fun canonicalIdentity(reader: TimelineStoreReader, serverId: String, otid: String): TimelineMessageId {
        val alias = otid.takeIf { it.isNotBlank() }?.let {
            reader.evidence("identity/otid/$it", 64 * 1024)?.decodeToString(throwOnInvalidSequence = true)
        }
        return TimelineMessageId(alias ?: serverId)
    }
}
