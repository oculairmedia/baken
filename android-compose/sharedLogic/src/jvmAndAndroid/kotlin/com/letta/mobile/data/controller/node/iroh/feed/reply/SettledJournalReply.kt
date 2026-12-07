package com.letta.mobile.data.controller.node.iroh.feed.reply

import com.letta.mobile.data.push.wire.WebPushCardBudget
import com.letta.mobile.data.runtime.messageText
import com.letta.mobile.data.runtime.stringField
import kotlinx.serialization.json.JsonObject

/** The latest visible assistant message from a turn, before the journal can compact or omit its body. */
internal class SettledJournalReply(val messageId: String, val runId: String?, val preview: String) {
    fun withRunId(runId: String) = SettledJournalReply(messageId, runId, preview)
}

/** Folds cumulative assistant snapshots by replacement and never retains other message bodies. */
internal class JournalReplyPreview(private val turnId: String) {
    private var assistant: SettledJournalReply? = null
    private var runId: String? = null

    fun observe(delta: JsonObject) {
        val observedRunId = delta.stringField("run_id")
        runId = observedRunId ?: runId
        if (delta.stringField("message_type") != "assistant_message") return
        val content = runCatching { delta.messageText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        // The host adds this same identity to stored rows when the turn settles. Its raw stream
        // id and the history row id come from different namespaces.
        val id = delta.stringField("logical_message_id") ?: delta.stringField("id") ?: turnId
        assistant = SettledJournalReply(id, observedRunId ?: runId, WebPushCardBudget.fitPreview(content))
    }

    fun settled(): SettledJournalReply? = assistant?.let { reply ->
        if (reply.runId == null && runId != null) reply.withRunId(checkNotNull(runId)) else reply
    }
}
