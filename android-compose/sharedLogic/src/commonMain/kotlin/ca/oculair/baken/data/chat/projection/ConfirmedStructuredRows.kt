package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.chat.voicecall.VoiceCallJournalEntry
import ca.oculair.baken.data.chat.voicecall.VoiceCallRecord
import ca.oculair.baken.data.messaging.inboundHint
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.model.UiSubagentNotification
import ca.oculair.baken.data.model.extractSubagentNotification
import ca.oculair.baken.data.timeline.TimelineEvent
import ca.oculair.baken.data.timeline.TimelineMessageType

/**
 * A confirmed event that renders as its own structured row rather than a message: a compaction
 * divider or a subagent's report carried in a user/assistant message.
 */
internal fun confirmedStructuredRow(ev: TimelineEvent.Confirmed): UiMessage? = when (ev.messageType) {
    TimelineMessageType.COMPACTION -> compactionUiMessage(ev)
    TimelineMessageType.USER ->
        VoiceCallJournalEntry.parse(ev.content)?.let { voiceCallUiMessage(ev, it) }
            ?: userNotification(ev)
    TimelineMessageType.ASSISTANT ->
        extractSubagentNotification(ev.content)?.let { subagentNotificationUiMessage(ev, it) }
    else -> null
}

/**
 * A live voice call's journal entry: still the user row that opened the agent's acknowledgement turn (so that turn keeps
 * its prompt), carrying the parsed call and no text, so nothing shows the entry's markup or its instruction to the agent.
 */
private fun voiceCallUiMessage(ev: TimelineEvent.Confirmed, record: VoiceCallRecord): UiMessage = UiMessage(
    id = ev.serverId,
    role = "user",
    content = "",
    timestamp = ev.date.toString(),
    agentId = ev.agentId,
    clientMessageId = ev.otid.takeIf { it.isNotBlank() },
    voiceCall = record,
)

private fun subagentNotificationUiMessage(ev: TimelineEvent.Confirmed, notification: UiSubagentNotification): UiMessage =
    UiMessage(
        id = ev.serverId,
        role = "assistant",
        content = "",
        timestamp = ev.date.toString(),
        runId = ev.runId,
        agentId = ev.agentId,
        stepId = ev.stepId,
        clientMessageId = ev.otid.takeIf { it.isNotBlank() },
        subagentNotification = notification,
    )

/** A compaction summary row; a blank summary still marks where it happened. */
private fun compactionUiMessage(ev: TimelineEvent.Confirmed): UiMessage = UiMessage(
    id = ev.serverId,
    role = "system",
    content = ev.content,
    timestamp = ev.date.toString(),
    agentId = ev.agentId,
    clientMessageId = ev.otid.takeIf { it.isNotBlank() },
    isCompaction = true,
)

private fun userNotification(ev: TimelineEvent.Confirmed): UiMessage? {
    // A card replaces the whole row, so a row that also carries an agent's message stays text. Text after
    // the notice alone is Letta Code's own transcript line and belongs to the card.
    if (inboundHint(id = null, owner = null, raw = ev.content) != null) return null
    return extractSubagentNotification(ev.content)?.let { subagentNotificationUiMessage(ev, it) }
}
