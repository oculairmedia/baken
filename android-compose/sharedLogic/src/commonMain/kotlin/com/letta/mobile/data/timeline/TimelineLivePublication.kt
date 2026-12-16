package com.letta.mobile.data.timeline

import com.letta.mobile.data.model.LettaMessage
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.timeline.snapshot.TimelineScope

/** One bounded active projection. Never contains resident settled pages. */
data class TimelineLiveBlock(
    val identity: TimelineMessageId,
    val message: UiMessage,
    val terminal: Boolean,
    val decodedBytes: Long,
    val settlement: TimelineRemoteRecord? = null,
)

data class TimelineLivePublication(
    val scope: TimelineScope,
    val generation: TimelineSelectionGeneration,
    val block: TimelineLiveBlock?,
    /** Non-null means committed; keep the live block until this row revision is observable. */
    val settlementRevision: Long? = null,
)

/** Shared reducer integration: exact terminal/tool/approval/A2UI policy belongs here, not in hosts. */
fun interface TimelineLiveReducer {
    suspend fun reduce(previous: TimelineLiveBlock?, frame: LettaMessage): TimelineLiveBlock
}

sealed interface TimelineSessionResult {
    data class Available(val engine: CanonicalTimelineEngine) : TimelineSessionResult
    data class Unavailable(val reason: String) : TimelineSessionResult
}

/** Host DI must bind a real transport ingest bridge, bounded store, and exact evidence implementation. */
fun interface TimelineEngineSessionFactory {
    suspend fun acquire(scope: TimelineScope): TimelineSessionResult
}
