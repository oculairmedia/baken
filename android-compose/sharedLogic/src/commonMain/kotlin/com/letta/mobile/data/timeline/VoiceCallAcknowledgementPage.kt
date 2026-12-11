package com.letta.mobile.data.timeline

import com.letta.mobile.data.chat.projection.CanvasArtifactReceipts
import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.chat.projection.voiceCallTurnRow
import com.letta.mobile.data.chat.voicecall.VoiceCallAcknowledgement
import com.letta.mobile.data.chat.voicecall.VoiceCallTurnRow

/**
 * [prepared] with the agent's bare acknowledgements of voice-call journal entries dropped (VoiceCallAcknowledgement), read
 * over the page's records in order. A record the page hides or has not decoded names no turn, so it neither opens nor
 * closes one. [complete] says the page holds the conversation's newest row; when it does not, a turn running to the
 * page's end may continue on the next page, so it is left as it is. Runs before run aggregation, so a hidden reply never
 * joins a run block, and keeps [prepared] aligned with [TimelinePageProjectionInput.records].
 */
internal fun TimelinePageProjectionInput.withoutVoiceCallAcknowledgements(
    prepared: List<TimelineSettledRecord>,
    complete: Boolean,
): List<TimelineSettledRecord> {
    val rows = prepared.map { record ->
        val render = record.preparedPresentation as? TimelineSettledPresentation.Render
        render?.let {
            timelineEventToUiMessage(it.event, context.ownAgentId, canvasReceipts[CanvasArtifactReceipts.eventKey(it.event)].orEmpty())
        }?.let(::voiceCallTurnRow) ?: VoiceCallTurnRow.Neutral
    }
    if (rows.none { it == VoiceCallTurnRow.Entry }) return prepared
    val hidden = VoiceCallAcknowledgement.hiddenIndices(rows, complete) { it }
    if (hidden.isEmpty()) return prepared
    return prepared.mapIndexed { index, record ->
        if (index in hidden) record.copy(preparedPresentation = TimelineSettledPresentation.Drop) else record
    }
}
