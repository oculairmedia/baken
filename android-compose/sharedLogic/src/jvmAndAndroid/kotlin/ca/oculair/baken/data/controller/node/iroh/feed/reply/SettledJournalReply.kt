package ca.oculair.baken.data.controller.node.iroh.feed.reply

import ca.oculair.baken.data.chat.voicecall.VoiceCallAcknowledgement
import ca.oculair.baken.data.chat.voicecall.VoiceCallJournalEntry
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.RunId
import ca.oculair.baken.data.push.wire.WebPushCardBudget
import ca.oculair.baken.data.runtime.messageText
import ca.oculair.baken.data.runtime.stringField
import kotlinx.serialization.json.JsonObject

/** The latest visible assistant message from a turn, before the journal can compact or omit its body. */
internal class SettledJournalReply(val messageId: MessageId, val runId: RunId?, val preview: String) {
    fun withRunId(runId: RunId) = SettledJournalReply(messageId, runId, preview)
}

/**
 * Folds cumulative assistant snapshots by replacement and never retains other message bodies. A turn whose prompt is a
 * voice call's journal entry and whose answer is a bare acknowledgement ([VoiceCallAcknowledgement]) settles no reply:
 * filing a call is not the agent answering the person, so it sends no "agent replied" push.
 */
internal class JournalReplyPreview(private val fallbackMessageId: MessageId) {
    private var assistant: SettledJournalReply? = null
    private var runId: RunId? = null
    private var filesVoiceCall = false
    private var acted = false
    private val replyText = LinkedHashMap<String, String>()

    fun observe(delta: JsonObject) {
        val observedRunId = delta.stringField("run_id")?.let(::RunId)
        runId = observedRunId ?: runId
        when (delta.stringField("message_type")) {
            USER_MESSAGE -> noteUser(delta)
            ASSISTANT_MESSAGE -> noteAssistant(delta, observedRunId)
            in ACTION_TYPES -> acted = true
        }
    }

    fun settled(): SettledJournalReply? {
        if (filesVoiceCall && !acted) {
            if (VoiceCallAcknowledgement.isBare(replyText.values.joinToString(" ") { it.trim() })) return null
        }
        return assistant?.let { reply ->
            if (reply.runId == null && runId != null) reply.withRunId(checkNotNull(runId)) else reply
        }
    }

    private fun noteUser(delta: JsonObject) {
        val text = runCatching { delta.messageText() }.getOrNull() ?: return
        if (VoiceCallJournalEntry.looksLikeEntry(text) && VoiceCallJournalEntry.parse(text) != null) filesVoiceCall = true
    }

    private fun noteAssistant(delta: JsonObject, observedRunId: RunId?) {
        val content = runCatching { delta.messageText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        // The host adds this same identity to stored rows when the turn settles. Its raw stream
        // id and the history row id come from different namespaces.
        val id = (delta.stringField("logical_message_id") ?: delta.stringField("id"))?.let(::MessageId) ?: fallbackMessageId
        // Cumulative snapshots replace their message's text. The whole trimmed reply is kept to judge it: cutting it short
        // first and trimming after could shave a reply just over the limit down to it ("... for noon " is 40 characters).
        if (filesVoiceCall) replyText[id.value] = content.trim()
        assistant = SettledJournalReply(id, observedRunId ?: runId, WebPushCardBudget.fitPreview(content))
    }

    private companion object {
        const val USER_MESSAGE = "user_message"
        const val ASSISTANT_MESSAGE = "assistant_message"
        val ACTION_TYPES = setOf("tool_call_message", "approval_request_message", "error_message")
    }
}
