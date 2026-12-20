package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.timeline.snapshot.StoredTimelineEvent
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.data.timeline.snapshot.TimelineSnapshotCodec
import ca.oculair.baken.data.timeline.snapshot.toConfirmedTimelineEvent

private const val MAINTENANCE_CHUNK_BYTES = 64 * 1024

/** Read a complete assistant suffix inside the caller's transaction, never a clipped prefix owner. */
internal suspend fun TimelineStoreReader.readAssistantTail(scope: TimelineScope, budget: TimelinePageBudget): Timeline {
    val metadata = metadata(TimelineReadPosition.Tail, budget.maxMetadataRows)
    var remaining = budget.maxDecodedBodyBytes
    val events = mutableListOf<TimelineEvent.Confirmed>()
    for (row in metadata.rows.asReversed().takeWhile { it.contentType == TIMELINE_EVENT_CONTENT_TYPE }) {
        val confirmed = readMaintenanceEvent(row.body, remaining, "Cleanup body budget exceeded")
        if (confirmed.messageType != TimelineMessageType.ASSISTANT) break
        remaining -= row.body.encodedBytes
        events.add(confirmed)
    }
    check(events.size < budget.maxMetadataRows || metadata.older == null) { "Cleanup tail exceeds bounded window" }
    return Timeline(conversationId = scope.conversationId, events = events.asReversed().toTimelinePersistentList())
}

internal suspend fun TimelineStoreTransaction.persistSuppressions(decisions: Set<AbandonedAssistantFragmentSuppression>): Int {
    var changed = 0
    for (decision in decisions) {
        val id = decision.serverId ?: continue
        val key = "suppression/server/$id"
        val bytes = TimelineSnapshotCodec.json.encodeToString(
            AbandonedAssistantFragmentSuppression.serializer(), decision,
        ).encodeToByteArray()
        if (evidence(key, MAINTENANCE_CHUNK_BYTES)?.contentEquals(bytes) != true) {
            putEvidence(key, bytes)
            changed++
        }
    }
    return changed
}

internal suspend fun TimelineStoreTransaction.settleUnresolvedTools(
    generation: Long,
    writer: TimelineCanonicalWriter,
    budget: TimelinePageBudget,
): Int {
    val entries = unresolvedTools(null, budget.maxMetadataRows)
    var remaining = budget.maxDecodedBodyBytes
    var count = 0
    for (entry in entries) {
        val identity = checkNotNull(entry.owner)
        if (!CanonicalToolIndex.stillUnresolved(this, generation, entry.callId, identity)) continue
        val key = checkNotNull(locate(identity)) { "Missing unresolved tool owner" }
        val row = metadata(TimelineReadPosition.Around(key), 1).rows.single { it.key == key }
        val event = readMaintenanceEvent(row.body, remaining, "Tool settlement budget exceeded")
        remaining -= row.body.encodedBytes
        val repaired = event.withMissingResult(entry)
        (writer as TimelineExactCanonicalWriter).mergeEvent(this, repaired)
        count++
    }
    return count
}

private fun TimelineEvent.Confirmed.withMissingResult(entry: TimelineToolIndexEntry): TimelineEvent.Confirmed {
    check(toolCalls.any { it.effectiveId == entry.callId }) { "Tool index owner mismatch" }
    val missing = DanglingToolCallResolver.NO_RESULT_MESSAGE
    return copy(
        toolReturnContent = toolReturnContent ?: missing,
        toolReturnIsError = toolReturnContent == null || toolReturnIsError,
        toolReturnContentByCallId = (toolReturnContentByCallId + (entry.callId to missing)).toTimelinePersistentMap(),
        toolReturnIsErrorByCallId = (toolReturnIsErrorByCallId + (entry.callId to true)).toTimelinePersistentMap(),
    )
}

private suspend fun TimelineStoreReader.readMaintenanceEvent(
    pointer: TimelineBodyPointer,
    remaining: Long,
    budgetError: String,
): TimelineEvent.Confirmed {
    require(pointer.encodedBytes <= remaining && pointer.encodedBytes <= Int.MAX_VALUE) { budgetError }
    val bytes = ByteArray(pointer.encodedBytes.toInt())
    var offset = 0
    while (offset < bytes.size) {
        val requested = minOf(MAINTENANCE_CHUNK_BYTES, bytes.size - offset)
        val chunk = body(pointer, offset.toLong(), requested)
        check(chunk.isNotEmpty() && chunk.size <= requested)
        chunk.copyInto(bytes, offset)
        offset += chunk.size
    }
    return TimelineSnapshotCodec.json.decodeFromString(StoredTimelineEvent.serializer(), bytes.decodeToString()).toConfirmedTimelineEvent()
}
