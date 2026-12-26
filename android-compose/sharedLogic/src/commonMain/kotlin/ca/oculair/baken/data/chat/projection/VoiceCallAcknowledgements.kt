package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.chat.voicecall.VoiceCallAcknowledgement
import ca.oculair.baken.data.chat.voicecall.VoiceCallTurnRow
import ca.oculair.baken.data.model.UiMessage

/*
 * The voice-call acknowledgement hide rule (VoiceCallAcknowledgement) over chat messages: every surface that lists a
 * conversation's messages (the render model, the settled page, the live overlay, the desktop's finished toast) asks here.
 */

/** [this] (oldest first) without the agent's bare acknowledgements of voice-call journal entries; the same list when none. */
fun List<UiMessage>.withoutVoiceCallAcknowledgements(): List<UiMessage> {
    val hidden = voiceCallAcknowledgementIndices(this)
    return if (hidden.isEmpty()) this else filterIndexed { index, _ -> index !in hidden }
}

/**
 * Whether the newest turn of [messages] (oldest first) is a voice call being filed: its journal entry, or the agent's bare
 * acknowledgement of it. Such a turn is not the agent replying to the person, so it raises no "agent replied" notification.
 */
internal fun endsWithVoiceCallAcknowledgement(messages: List<UiMessage>): Boolean {
    val newest = messages.lastOrNull() ?: return false
    return newest.voiceCall != null || messages.lastIndex in voiceCallAcknowledgementIndices(messages)
}

/** The indices of [messages] (oldest first) the voice-call acknowledgement rule hides. */
internal fun voiceCallAcknowledgementIndices(messages: List<UiMessage>): Set<Int> =
    if (messages.none { it.voiceCall != null }) emptySet() else VoiceCallAcknowledgement.hiddenIndices(messages, rowOf = ::voiceCallTurnRow)

/** What [message] is to the voice-call acknowledgement rule. */
internal fun voiceCallTurnRow(message: UiMessage): VoiceCallTurnRow = when {
    message.voiceCall != null -> VoiceCallTurnRow.Entry
    message.role == "user" || message.subagentNotification != null || message.isCompaction -> VoiceCallTurnRow.Prompt
    message.isError || message.role != "assistant" -> VoiceCallTurnRow.Action
    message.isReasoning -> VoiceCallTurnRow.Thought
    message.carriesOnlyText() -> VoiceCallTurnRow.Reply(message.content)
    else -> VoiceCallTurnRow.Action
}
