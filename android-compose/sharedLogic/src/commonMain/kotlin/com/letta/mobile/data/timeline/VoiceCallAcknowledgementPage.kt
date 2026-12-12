package com.letta.mobile.data.timeline

import com.letta.mobile.data.chat.projection.CanvasArtifactReceipts
import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.chat.projection.voiceCallTurnRow
import com.letta.mobile.data.chat.voicecall.VoiceCallAcknowledgement
import com.letta.mobile.data.chat.voicecall.VoiceCallTurnRow

/**
 * [prepared] with the agent's bare acknowledgements of voice-call journal entries dropped (VoiceCallAcknowledgement), read
 * over the page's records in order. A record the page already hides names no turn, so it neither opens nor closes one. A
 * record not decoded (a body too large to read inline, deferred to its card) is unknown: it is never dropped, and the turn
 * it lies in is not judged ([VoiceCallTurnRow.Undecoded]). [complete] says the page holds the conversation's newest row;
 * when it does not, a turn running to the page's end may continue on the next page, so it is left as it is.
 *
 * Pages are read one at a time, so an entry on one page and its acknowledgement on the next are never paired: the entry's
 * turn runs to its page's end (not judged) and the acknowledgement opens its page with no entry before it. Both stay
 * visible. Pairing them would read neighbouring pages (decoding rows the page budget did not pay for) on every page load
 * to hide one word, so a "Noted." on the far side of a page edge is shown, as is anything this rule cannot prove bare.
 * Runs before run aggregation, so a hidden reply never joins a run block, and keeps [prepared] aligned with
 * [TimelinePageProjectionInput.records].
 */
internal fun TimelinePageProjectionInput.withoutVoiceCallAcknowledgements(
    prepared: List<TimelineSettledRecord>,
    complete: Boolean,
): List<TimelineSettledRecord> {
    val rows = prepared.map { record ->
        when (val presentation = record.preparedPresentation) {
            is TimelineSettledPresentation.Render -> timelineEventToUiMessage(
                presentation.event, context.ownAgentId, canvasReceipts[CanvasArtifactReceipts.eventKey(presentation.event)].orEmpty(),
            )?.let(::voiceCallTurnRow) ?: VoiceCallTurnRow.Neutral
            TimelineSettledPresentation.Drop -> VoiceCallTurnRow.Neutral
            TimelineSettledPresentation.Defer, null -> VoiceCallTurnRow.Undecoded
        }
    }
    if (rows.none { it == VoiceCallTurnRow.Entry }) return prepared
    val hidden = VoiceCallAcknowledgement.hiddenIndices(rows, complete) { it }
    if (hidden.isEmpty()) return prepared
    return prepared.mapIndexed { index, record ->
        if (index in hidden) record.copy(preparedPresentation = TimelineSettledPresentation.Drop) else record
    }
}
