package com.letta.mobile.data.timeline

import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.model.UiApprovalRequest
import com.letta.mobile.data.timeline.snapshot.StoredTimelineEvent
import com.letta.mobile.data.timeline.snapshot.TimelineSnapshotCodec
import com.letta.mobile.data.timeline.snapshot.toConfirmedTimelineEvent
import com.letta.mobile.ui.common.GroupPosition

/** Readiness is explicit: a pointer or correction is a visible row, never an absent message. */
enum class TimelineRowReadiness { Ready, BodyRequired, CorrectionRequired, Opaque, Suppressed }

data class TimelineProjectedRow(
    val record: TimelineSettledRecord,
    val readiness: TimelineRowReadiness,
    val item: ChatRenderItem?,
    val a2ui: List<com.letta.mobile.data.a2ui.A2uiMessage> = emptyList(),
) {
    val presentedRevision: Pair<TimelineMessageId, Long>?
        get() = if (readiness == TimelineRowReadiness.Ready || readiness == TimelineRowReadiness.Suppressed)
            record.key.identity to record.revision else null
}

/** One message-addressable segment per ledger row; no run-wide history materialization. */
fun projectTimelineRow(record: TimelineSettledRecord, ownAgentId: String? = null): TimelineProjectedRow {
    val readiness = when {
        record.deferredCorrections > 0 -> TimelineRowReadiness.CorrectionRequired
        record.isPreview -> TimelineRowReadiness.BodyRequired
        record.contentType != "application/vnd.letta.timeline-event+json;version=1" -> TimelineRowReadiness.Opaque
        else -> TimelineRowReadiness.Ready
    }
    if (readiness != TimelineRowReadiness.Ready) return TimelineProjectedRow(record, readiness, null)
    val event = TimelineSnapshotCodec.json.decodeFromString(
        StoredTimelineEvent.serializer(), record.body.decodeToString(throwOnInvalidSequence = true),
    ).toConfirmedTimelineEvent()
    val projected = timelineEventToUiMessage(event, ownAgentId)
        ?: return TimelineProjectedRow(record, TimelineRowReadiness.Suppressed, null)
    val extraction = com.letta.mobile.data.a2ui.A2uiHistoryExtractor.extract(projected.content)
    val message = projected.copy(content = extraction.content)
    val item = if (message.runId != null) ChatRenderItem.RunBlock(
        message.runId, listOf(message to GroupPosition.None), stableKey = "segment-${record.key.identity.value}",
    ) else ChatRenderItem.Single(message, GroupPosition.None, keyOverride = "segment-${record.key.identity.value}")
    return TimelineProjectedRow(record, TimelineRowReadiness.Ready, item, extraction.messages)
}

data class TimelineSessionStatus(
    val streaming: Boolean = false,
    val awaitingPresentation: Boolean = false,
    val approvalRequests: List<UiApprovalRequest> = emptyList(),
    val newestMessageId: String? = null,
)

fun TimelineLivePublication?.sessionStatus(ownAgentId: String? = null): TimelineSessionStatus {
    if (this == null) return TimelineSessionStatus()
    val events = block.events.ifEmpty { block.records.mapNotNull { it.message.toTimelineEvent(0.0) } }
    val messages = events.mapNotNull { timelineEventToUiMessage(it, ownAgentId) }
    return TimelineSessionStatus(
        streaming = !block.terminal,
        awaitingPresentation = settlementRevision != null,
        approvalRequests = messages.mapNotNull { it.approvalRequest },
        newestMessageId = messages.lastOrNull()?.id,
    )
}
