package com.letta.mobile.data.controller.node.iroh.feed.reply

import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.model.RunId
import com.letta.mobile.data.push.wire.WebPushCardBudget
import com.letta.mobile.data.runtime.messageText
import com.letta.mobile.data.runtime.stringField
import kotlinx.serialization.json.JsonObject

/** The latest visible assistant message from a turn, before the journal can compact or omit its body. */
internal class SettledJournalReply(
    val messageId: MessageId,
    val runId: RunId?,
    val preview: String,
    val clientMessageId: String? = null,
    val fullText: String = preview,
) {
    fun withRunId(runId: RunId) = SettledJournalReply(messageId, runId, preview, clientMessageId, fullText)

    fun withClientMessageId(clientMessageId: String?) = SettledJournalReply(messageId, runId, preview, clientMessageId, fullText)
}

/** Folds cumulative assistant snapshots by replacement and never retains other message bodies. */
internal class JournalReplyPreview(private val fallbackMessageId: MessageId) {
    private var assistant: SettledJournalReply? = null
    private var runId: RunId? = null

    fun observe(delta: JsonObject) {
        val observedRunId = delta.stringField("run_id")?.let(::RunId)
        runId = observedRunId ?: runId
        if (delta.stringField("message_type") != "assistant_message") return
        val content = runCatching { delta.messageText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        // The host adds this same identity to stored rows when the turn settles. Its raw stream
        // id and the history row id come from different namespaces.
        val id = (delta.stringField("logical_message_id") ?: delta.stringField("id"))?.let(::MessageId) ?: fallbackMessageId
        assistant = SettledJournalReply(
            id,
            observedRunId ?: runId,
            preview = WebPushCardBudget.fitPreview(content),
            fullText = content,
        )
    }

    fun settled(): SettledJournalReply? = assistant?.let { reply ->
        if (reply.runId == null && runId != null) reply.withRunId(checkNotNull(runId)) else reply
    }
}
