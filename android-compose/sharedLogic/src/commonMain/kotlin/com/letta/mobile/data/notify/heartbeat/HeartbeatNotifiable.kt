package com.letta.mobile.data.notify.heartbeat

import com.letta.mobile.data.chat.voicecall.VoiceCallAcknowledgement
import com.letta.mobile.data.chat.voicecall.VoiceCallJournalEntry
import com.letta.mobile.data.chat.voicecall.VoiceCallTurnRow
import com.letta.mobile.data.repository.ConversationInspectorMessage

/** What a heartbeat scan's window of a conversation's newest messages has to notify about. */
sealed interface HeartbeatNotifiable {
    /** [message] is the newest message worth a notification. */
    data class Found(val message: ConversationInspectorMessage) : HeartbeatNotifiable

    /**
     * The newest message worth a notification is the agent's bare acknowledgement of a voice call's journal entry: the
     * host filing a call, not the agent answering the person. Nothing is notified, and the window is settled.
     */
    data object VoiceCallFiled : HeartbeatNotifiable

    /** The window holds nothing worth a notification. */
    data object None : HeartbeatNotifiable
}

/**
 * The heartbeat fallback's one decision of what to notify about, from a window of a conversation's messages, newest first:
 * the newest assistant, system or approval message with text, unless it belongs to the agent's bare acknowledgement of a
 * voice call (VoiceCallAcknowledgement), which the timeline hides and no notification announces.
 */
object HeartbeatNotifiables {
    private val NOTIFIABLE_MESSAGE_TYPES = setOf(
        "assistant_message",
        "system_message",
        "approval_request_message",
        "approval_response_message",
    )

    fun pick(newestFirst: List<ConversationInspectorMessage>): HeartbeatNotifiable {
        val newestIndex = newestFirst.indexOfFirst { it.isNotifiable() }
        if (newestIndex < 0) return HeartbeatNotifiable.None
        val chronological = newestFirst.asReversed()
        val hidden = VoiceCallAcknowledgement.hiddenIndices(chronological) { it.turnRow() }
        return if (newestFirst.lastIndex - newestIndex in hidden) {
            HeartbeatNotifiable.VoiceCallFiled
        } else {
            HeartbeatNotifiable.Found(newestFirst[newestIndex])
        }
    }

    private fun ConversationInspectorMessage.isNotifiable(): Boolean = summary.isNotBlank() && messageType in NOTIFIABLE_MESSAGE_TYPES

    private fun ConversationInspectorMessage.turnRow(): VoiceCallTurnRow = when (messageType) {
        "user_message" -> if (VoiceCallJournalEntry.parse(summary) != null) VoiceCallTurnRow.Entry else VoiceCallTurnRow.Prompt
        "assistant_message" -> VoiceCallTurnRow.Reply(summary)
        "reasoning_message", "hidden_reasoning_message" -> VoiceCallTurnRow.Thought
        "stop_reason", "usage_statistics", "ping" -> VoiceCallTurnRow.Neutral
        else -> VoiceCallTurnRow.Action
    }
}
