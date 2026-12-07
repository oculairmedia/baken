package com.letta.mobile.data.controller.node.iroh.push

import com.letta.mobile.data.controller.node.iroh.feed.JournalKey
import com.letta.mobile.data.controller.node.iroh.feed.reply.SettledJournalReply
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.IdFormats
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.runtime.PendingApprovalDetails
import com.letta.mobile.data.runtime.TurnRuntimeKey
import com.letta.mobile.data.serialization.LettaJson
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.encodeToString

/** One bounded card and the policy needed to deliver it. */
internal class WebPushNotification private constructor(
    val card: WebPushCard,
    val ttlSeconds: Int,
    val topic: String?,
    val approval: PushApprovalToken? = null,
) {
    companion object {
        fun reply(key: JournalKey, summary: SettledJournalReply) = WebPushNotification(
            card = WebPushCard.TurnReply(
                agentId = key.agentId.value,
                conversationId = key.notificationConversation().value,
                messageId = summary.messageId.value,
                runId = summary.runId?.value,
                preview = summary.preview,
            ),
            ttlSeconds = 1.days.inWholeSeconds.toInt(),
            topic = null,
        )

        fun approval(runtime: TurnRuntimeKey, details: PendingApprovalDetails): WebPushNotification? {
            if (details.approvalId.isBlank()) return null
            if (runtime.agentId.isBlank() || runtime.conversationId.isBlank()) return null
            val key = JournalKey.of(AgentId(runtime.agentId), ConversationId(runtime.conversationId))
            if (key.agentId.value != runtime.agentId) return null
            val conversation = key.notificationConversation()
            return WebPushNotification(
                card = WebPushCard.ApprovalNeeded(
                    agentId = key.agentId.value,
                    conversationId = conversation.value,
                    requestId = details.approvalId,
                    toolName = details.toolName,
                ),
                ttlSeconds = 1.hours.inWholeSeconds.toInt(),
                topic = approvalTopic(key.agentId, conversation),
                approval = PushApprovalToken(runtime, details.approvalId),
            )
        }
    }
}

internal data class PushApprovalToken(val runtime: TurnRuntimeKey, val approvalId: String)

private fun JournalKey.notificationConversation(): ConversationId =
    if (conversationId.value == IdFormats.DEFAULT_CONVERSATION_ID) {
        ConversationId(IdFormats.defaultConversationIdFor(agentId.value))
    } else {
        conversationId
    }

private fun approvalTopic(agentId: AgentId, conversationId: ConversationId): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("${agentId.value}\u0000${conversationId.value}".encodeToByteArray())
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.copyOf(TOPIC_HASH_BYTES))
}

// 16 bytes encode as 22 URL-safe characters, below RFC 8030's 32-character limit.
private const val TOPIC_HASH_BYTES = 16

/** Adds the originating host's optional display name to either wire card. */
internal fun WebPushCard.withAgentName(name: String?): WebPushCard =
    when (this) {
        is WebPushCard.TurnReply -> copy(agentName = name)
        is WebPushCard.ApprovalNeeded -> copy(agentName = name)
    }

/** Fits the serialized card without changing the IDs used for deep links and deduplication. */
internal fun WebPushCard.encodeBounded(): ByteArray? {
    encodeWithinBudget()?.let { return it }
    return when (this) {
        is WebPushCard.ApprovalNeeded -> copy(agentName = null, toolName = null).encodeWithinBudget()
        is WebPushCard.TurnReply -> copy(agentName = null, conversationSummary = null).encodeReplyPreview()
    }
}

private fun WebPushCard.TurnReply.encodeReplyPreview(): ByteArray? {
    encodeWithinBudget()?.let { return it }
    var fitted = copy(preview = "").encodeWithinBudget() ?: return null
    var low = 0
    var high = preview.length
    // JSON escaping can make a UTF-8 prefix larger on the wire than it was in the journal.
    while (low <= high) {
        val middle = low + (high - low) / 2
        val end = preview.codePointBoundary(middle)
        val encoded = copy(preview = preview.substring(0, end) + "…").encodeWithinBudget()
        if (encoded == null) {
            high = middle - 1
        } else {
            low = middle + 1
            fitted = encoded
        }
    }
    return fitted
}

private fun String.codePointBoundary(index: Int): Int {
    if (index !in 1 until length) return index
    return if (Character.isSurrogatePair(this[index - 1], this[index])) index - 1 else index
}

private fun WebPushCard.encodeWithinBudget(): ByteArray? =
    LettaJson.wire.encodeToString(this).encodeToByteArray().takeIf { it.size <= MAX_PAYLOAD_BYTES }

private const val MAX_PAYLOAD_BYTES = 1_500
